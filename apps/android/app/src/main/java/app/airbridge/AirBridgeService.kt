package app.airbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.Uri
import android.provider.DocumentsContract
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelUuid
import java.net.Socket
import java.io.IOException
import java.security.SecureRandom
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject
import android.util.Base64

private val AIRBRIDGE_UUID = UUID.fromString("3bb1b27c-9b4a-4fe1-a578-2e1bb9f82110")

internal data class QueuedFileView(val id: String, val name: String)

class AirBridgeService : Service() {
    private data class PendingFile(val uri: Uri, val name: String, val size: Long, val retried: Boolean = false, val resumeId: String? = null, val attempts: Int = 0, val readyAt: Long = 0, val queueId: String = UUID.randomUUID().toString())
    private data class TransferDecision(val id: String, val destination: Uri?)
    // One worker blocks in accept(); additional workers handle outgoing peer connections.
    private val executor = Executors.newCachedThreadPool()
    private var nsd: NsdManager? = null
    private var advertiser: AdvertiseCallback? = null
    private var scanner: ScanCallback? = null
    private val discoveryHandler = Handler(Looper.getMainLooper())
    @Volatile private var discovery: NsdManager.DiscoveryListener? = null
    @Volatile private var activeSocket: Socket? = null
    @Volatile private var transferActive = false
    @Volatile private var cancellationRequested = false
    private val connecting = AtomicBoolean(false)
    private val outgoingClipboard = ConcurrentLinkedQueue<String>()
    private val outgoingFiles = ConcurrentLinkedQueue<PendingFile>()
    private val queueGate = Any()
    private var retryOffer: PendingFile? = null
    private class ResumeDisconnectedException(val transferId: String, cause: IOException) : IOException("Transfer interrupted", cause)
    private class OfferDisconnectedException : IOException("Windows disconnected before accepting the offer")
    private fun updateQueue() {
        TransferMeter.queueItems.value = listOfNotNull(retryOffer?.let { QueuedFileView(it.queueId, it.name) }) + outgoingFiles.map { QueuedFileView(it.queueId, it.name) }
    }

    private fun takeQueuedFile(): PendingFile? = synchronized(queueGate) {
        if (TransferMeter.queuePaused.value || (retryOffer?.readyAt ?: 0) > android.os.SystemClock.elapsedRealtime()) null
        else (retryOffer?.also { retryOffer = null } ?: outgoingFiles.poll()).also {
            if (it != null) updateQueue()
        }
    }
    private val transferDecisions = LinkedBlockingQueue<TransferDecision>()

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "AirBridge connection", NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false)
        })
        val transferChannel = NotificationChannel(TRANSFER_CHANNEL, "File transfer alerts", NotificationManager.IMPORTANCE_HIGH).apply {
            enableVibration(true)
            enableLights(true)
            setShowBadge(true)
        }
        manager.createNotificationChannel(transferChannel)
        val notification: Notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_airbridge)
            .setContentTitle("AirBridge is active")
            .setContentIntent(openAppFromStatus())
            .setContentText("Discovering trusted devices over Wi-Fi and Bluetooth LE")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(NOTIFICATION_ID, notification)
        startWifi()
        startBle()
    }

    private fun startWifi() {
        nsd = getSystemService(Context.NSD_SERVICE) as NsdManager
        startDiscovery()
    }

    private fun restartDiscovery(listener: NsdManager.DiscoveryListener) {
        discoveryHandler.postDelayed({
            if (stopping || discovery !== listener) return@postDelayed
            discovery = null
            stopDiscovery(listener)
            connecting.set(false)
            startDiscovery()
        }, 3000)
    }

    private fun startDiscovery() {
        val manager = nsd ?: return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                if (discovery === this) updateNotification("Searching for Windows on Wi-Fi")
            }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                if (discovery !== this) return
                updateNotification("Wi-Fi discovery failed ($errorCode)")
                restartDiscovery(this)
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                if (discovery === this) updateNotification("Could not stop Wi-Fi discovery ($errorCode)")
            }
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceName.contains("Windows", ignoreCase = true)) updateNotification("Windows left Wi-Fi discovery range")
            }
            override fun onServiceFound(info: NsdServiceInfo) {
                if (stopping || discovery !== this || !info.serviceName.contains("Windows", ignoreCase = true)) return
                val currentDiscovery = this
                if (PairingStore.load(this@AirBridgeService) == null) {
                    updateNotification("Pair with Windows in AirBridge first")
                    return
                }
                if (!connecting.compareAndSet(false, true)) return
                updateNotification("Windows found; resolving connection")
                manager.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        if (discovery !== currentDiscovery) return
                        updateNotification("Windows found but resolve failed ($errorCode)")
                        restartDiscovery(currentDiscovery)
                    }
                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        if (stopping || discovery !== currentDiscovery) return
                        updateNotification("Connecting to Windows over Wi-Fi")
                        executor.execute {
                            while (!stopping && !Thread.currentThread().isInterrupted) {
                                var tcpConnected = false
                                try {
                                    val storedSecret = PairingStore.load(this@AirBridgeService)
                                        ?: throw IOException("Pair with Windows first")
                                    val qrEnrollment = storedSecret.size == 33
                                    val pairingSecret = if (qrEnrollment) storedSecret.copyOfRange(1, 33) else storedSecret
                                    Socket().use { socket ->
                                        activeSocket = socket
                                        socket.connect(java.net.InetSocketAddress(serviceInfo.host, serviceInfo.port), 5000)
                                        tcpConnected = true
                                        socket.soTimeout = 10_000
                                        val writer = socket.getOutputStream().buffered(256 * 1024).bufferedWriter()
                                        val reader = FrameReader(socket.getInputStream().reader(Charsets.UTF_8))
                                        val clientNonce = ByteArray(32).also { SecureRandom().nextBytes(it) }
                                        writeLine(writer, JSONObject().put("type", "pair_hello").put("enrollment", if (qrEnrollment) "qr" else "").put("nonce", Base64.encodeToString(clientNonce, Base64.NO_WRAP)).toString())
                                        val challenge = JSONObject(reader.readLine() ?: throw IOException("Windows closed during pairing"))
                                        if (challenge.optString("type") == "pair_rejected") throw IOException("Pairing code rejected")
                                        if (challenge.optString("type") != "challenge") throw IOException("Unexpected pairing response")
                                        val serverNonce = Base64.decode(challenge.getString("nonce"), Base64.NO_WRAP)
                                        if (serverNonce.size != 32) throw IOException("Invalid server nonce")
                                        val proof = hmac(pairingSecret, combine("AirBridge/client-proof/v1".toByteArray(), clientNonce, serverNonce))
                                        writeLine(writer, JSONObject().put("type", "pair_proof").put("proof", Base64.encodeToString(proof, Base64.NO_WRAP)).toString())
                                        val pairResult = JSONObject(reader.readLine() ?: throw IOException("Windows closed during pairing"))
                                        if (pairResult.optString("type") == "pair_rejected") throw IOException("Pairing code rejected")
                                        if (pairResult.optString("type") != "pair_ok") throw IOException("Unexpected pairing response")
                                        val expected = hmac(pairingSecret, combine("AirBridge/server-proof/v1".toByteArray(), clientNonce, serverNonce))
                                        val supplied = Base64.decode(pairResult.getString("proof"), Base64.NO_WRAP)
                                        if (!java.security.MessageDigest.isEqual(expected, supplied)) throw IOException("Windows authentication failed")
                                        val sessionKey = hmac(pairingSecret, combine("AirBridge/session-key/v1".toByteArray(), clientNonce, serverNonce))
                                        if (storedSecret.size != 32) {
                                            val paired = JSONObject(readEncrypted(reader, sessionKey) ?: throw IOException("Windows closed during pairing"))
                                            if (paired.optString("type") != "pair_key") throw IOException("Missing paired key")
                                            val pairedKey = Base64.decode(paired.getString("key"), Base64.NO_WRAP)
                                            if (pairedKey.size != 32) throw IOException("Invalid paired key")
                                            PairingStore.save(this@AirBridgeService, pairedKey)
                                        }
                                        TransferMeter.connected.value = true
                                        updateNotification("Connected to Windows")
                                        while (!Thread.currentThread().isInterrupted) {
                                            Thread.sleep(5000)
                                            writeEncrypted(writer, sessionKey, "{\"version\":1,\"type\":\"ping\"}")
                                            while (true) {
                                                val outgoing = outgoingClipboard.poll() ?: break
                                                writeEncrypted(writer, sessionKey, JSONObject().put("version", 1).put("type", "clipboard.update").put("text", outgoing).toString())
                                            }
                                            val file = takeQueuedFile()
                                            var gotPong = false
                                            if (file == null) {
                                                while (!gotPong) gotPong = handleSessionMessage(reader, writer, sessionKey)
                                            } else {
                                                transferActive = true
                                                cancellationRequested = false
                                                try {
                                                updateNotification("Waiting for Windows to accept ${file.name}")
                                                val id = file.resumeId ?: UUID.randomUUID().toString()
                                                val digest = MessageDigest.getInstance("SHA-256")
                                                contentResolver.openInputStream(file.uri)?.use { input ->
                                                    val buffer = ByteArray(8192)
                                                    while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
                                                } ?: throw IOException("Could not open the selected file")
                                                val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
                                                writeEncrypted(writer, sessionKey, JSONObject().put("version", 1).put("type", "transfer.offer").put("id", id).put("name", file.name).put("size", file.size).put("sha256", sha256).put("resume", true).put("autoResume", true).put("resumeOnly", file.resumeId != null).put("maxChunkBytes", TRANSFER_CHUNK_SIZE).put("compactChunks", true).toString())
                                                var offset = 0L
                                                var prefix = ""
                                                var chunkSize = LEGACY_CHUNK_SIZE
                                                var compactChunks = false
                                                val chunkContext = "AirBridge/chunk/v2:$id".toByteArray()
                                                var negotiated = false
                                                var accepted = false
                                                var rejected = false
                                                val previousTimeout = socket.soTimeout
                                                socket.soTimeout = 130_000
                                                try {
                                                while (!accepted && !rejected) {
                                                    val response = try {
                                                        readEncrypted(reader, sessionKey)
                                                    } catch (_: java.net.SocketException) {
                                                        throw OfferDisconnectedException()
                                                    } catch (_: java.net.SocketTimeoutException) {
                                                        throw OfferDisconnectedException()
                                                    }
                                                    val incoming = JSONObject(response ?: throw OfferDisconnectedException())
                                                    when (incoming.optString("type")) {
                                                        "pong" -> gotPong = true
                                                        "clipboard.update" -> applyRemoteClipboard(incoming)
                                                        "transfer.accept" -> {
                                                            if (incoming.optString("id") != id) throw IOException("Windows accepted a different file transfer")
                                                            chunkSize = incoming.optInt("maxChunkBytes", LEGACY_CHUNK_SIZE).coerceIn(LEGACY_CHUNK_SIZE, TRANSFER_CHUNK_SIZE)
                                                            compactChunks = incoming.optBoolean("compactChunks")
                                                            negotiated = incoming.optBoolean("autoResume")
                                                            offset = incoming.optLong("offset", 0L)
                                                            prefix = incoming.optString("prefix")
                                                            accepted = true
                                                        }
                                                        "transfer.reject" -> {
                                                            if (incoming.optString("id") != id) throw IOException("Windows rejected a different file transfer")
                                                            rejected = true
                                                            TransferMeter.live.value = null
                                                            transferActive = false
                                                            recordTransfer("Declined · ${file.name}", file.uri,true)
                                                            updateNotification("Windows declined file: ${file.name.take(45)}")
                                                        }
                                                    }
                                                }
                                                } finally {
                                                    runCatching { socket.soTimeout = previousTimeout }
                                                }
                                                if (accepted) {
                                                    contentResolver.openInputStream(file.uri)?.use { input ->
                                                        val buffer = ByteArray(chunkSize)
                                                        var sequence = 0
                                                        if (offset !in 0..file.size) throw IOException("Invalid resume offset")
                                                        if (offset > 0) {
                                                            hashPrefix(input, offset, digest)
                                                            if (!digest.digest().hex().equals(prefix, ignoreCase = true)) {
                                                                writeEncrypted(writer, sessionKey, JSONObject().put("version", 1).put("type", "transfer.cancel").put("id", id).toString())
                                                                throw IOException("Saved data did not match the source. Send again to start over.")
                                                            }
                                                        }
                                                        val meter = TransferMeter()
                                                        var sent = offset
                                                        TransferMeter.canPauseSend.value = negotiated
                                                        while (true) {
                                                            while (TransferMeter.sendPaused.value && !cancellationRequested) {
                                                                try {
                                                                    writeEncrypted(writer, sessionKey, JSONObject().put("version", 1).put("type", "transfer.wait").put("id", id).toString())
                                                                } catch (error: IOException) {
                                                                    throw ResumeDisconnectedException(id, error)
                                                                }
                                                                repeat(10) {
                                                                    if (TransferMeter.sendPaused.value && !cancellationRequested) Thread.sleep(100)
                                                                }
                                                            }
                                                            val count = input.read(buffer)
                                                            if (count < 0) break
                                                            sent += count
                                                            meter.report("Sending " + file.name, sent, file.size, offset)
                                                            if (sent > file.size) throw IOException("Selected file changed during transfer")
                                                            try {
                                                                if (compactChunks) {
                                                                    writeCompactChunk(writer, sessionKey, chunkContext, sequence++, buffer, count)
                                                                } else {
                                                                    writeEncrypted(writer, sessionKey, JSONObject().put("version", 1).put("type", "transfer.chunk").put("id", id).put("sequence", sequence++).put("data", Base64.encodeToString(buffer, 0, count, Base64.NO_WRAP)).toString())
                                                                }
                                                            } catch (error: IOException) {
                                                                if (negotiated) throw ResumeDisconnectedException(id, error)
                                                                throw error
                                                            }
                                                        }
                                                        if (sent != file.size) throw IOException("Selected file changed during transfer")
                                                    } ?: throw IOException("Could not reopen the selected file")
                                                    writeEncrypted(writer, sessionKey, JSONObject().put("version", 1).put("type", "transfer.complete").put("id", id).put("size", file.size).toString())
                                                    val ack = JSONObject(readEncrypted(reader, sessionKey) ?: throw IOException("Windows closed before confirming the file"))
                                                    if (ack.optString("type") != "transfer.complete_ack" || ack.optString("id") != id) throw IOException("Windows did not confirm the file")
                                                    TransferMeter.live.value = null
                                                    transferActive = false
                                                    updateNotification("Connected to Windows")
                                                    notifyTransferComplete(sent = true, name = file.name, size = file.size, uri=file.uri)
                                                }
                                                } catch (error: Exception) {
                                                    synchronized(queueGate) {
                                                        if (error is ResumeDisconnectedException && file.attempts < 3 && !cancellationRequested) {
                                                            retryOffer = file.copy(retried = true, resumeId = error.transferId, attempts = file.attempts + 1,
                                                                readyAt = android.os.SystemClock.elapsedRealtime() + 2000L * (file.attempts + 1))
                                                            updateQueue()
                                                        } else if (error is OfferDisconnectedException && (!file.retried || file.resumeId != null && file.attempts < 3) && !cancellationRequested) {
                                                            retryOffer = file.copy(retried = true, attempts = file.attempts + 1,
                                                                readyAt = android.os.SystemClock.elapsedRealtime() + 2000L * (file.attempts + 1))
                                                            updateQueue()
                                                        } else {
                                                            recordTransfer((if (cancellationRequested) "Canceled" else "Send interrupted") + " · " + file.name, file.uri, true)
                                                        }
                                                    }
                                                    throw error
                                                } finally {
                                                    TransferMeter.canPauseSend.value = false
                                                    TransferMeter.sendPaused.value = false
                                                }
                                            }
                                            while (!gotPong) {
                                                if (handleSessionMessage(reader, writer, sessionKey)) gotPong = true
                                            }
                                        }
                                    }
                                } catch (error: InterruptedException) {
                                    TransferMeter.connected.value = false
                                    Thread.currentThread().interrupt()
                                    break
                                } catch (error: Exception) {
                                    TransferMeter.connected.value = false
                                    if (cancellationRequested) {
                                        cancellationRequested = false
                                        TransferMeter.live.value = null
                                        transferActive = false
                                        updateNotification("Transfer canceled; reconnecting")
                                    } else {
                                        TransferMeter.live.value = null
                                        transferActive = false
                                        android.util.Log.w("AirBridge", "Windows connection lost; retrying", error)
                                        updateNotification(if (error.message == "Pairing code rejected") "Pairing rejected. Generate a fresh QR code or manual code on Windows." else "Retry: ${error.message ?: error.javaClass.simpleName}".take(80))
                                    }
                                    if (!tcpConnected && error is IOException) {
                                        restartDiscovery(currentDiscovery)
                                        break
                                    }
                                    try { Thread.sleep(3000) } catch (_: InterruptedException) {
                                        Thread.currentThread().interrupt()
                                        break
                                    }
                                }
                            }
                        }
                    }
                })
            }
        }
        discovery = listener
        manager.discoverServices("_airbridge._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
    }

    private fun hmac(key: ByteArray, input: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(input)
    }

    private fun combine(vararg parts: ByteArray): ByteArray = parts.fold(ByteArray(0)) { result, part -> result + part }

    private fun writeLine(writer: java.io.BufferedWriter, line: String) {
        writer.write(line)
        writer.newLine()
        writer.flush()
    }

    private val random = SecureRandom()

    private fun writeEncrypted(writer: java.io.BufferedWriter, key: ByteArray, message: String) {
        val nonce = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD("AirBridge/v1".toByteArray())
        val encrypted = cipher.doFinal(message.toByteArray())
        writeLine(writer, JSONObject().put("type", "secure").put("data", Base64.encodeToString(nonce + encrypted, Base64.NO_WRAP)).toString())
    }

    private fun handleSessionMessage(reader: FrameReader, writer: java.io.BufferedWriter, key: ByteArray): Boolean {
        val incoming = JSONObject(readEncrypted(reader, key) ?: throw IOException("Windows closed the connection"))
        when (incoming.optString("type")) {
            "pong" -> return true
            "clipboard.update" -> applyRemoteClipboard(incoming)
            "transfer.offer" -> receiveIncomingFile(reader, writer, key, incoming)
            else -> android.util.Log.w("AirBridge", "Ignoring unsupported secure message")
        }
        return false
    }

    private fun receiveIncomingFile(reader: FrameReader, writer: java.io.BufferedWriter, key: ByteArray, offer: JSONObject) {
        val id = offer.optString("id")
        val name = offer.optString("name", "file").substringAfterLast('/').substringAfterLast('\\')
        val size = offer.optLong("size", -1)
        val expectedHash = offer.optString("sha256")
        if (runCatching { UUID.fromString(id) }.isFailure || size < 0 || expectedHash.length != 64) throw IOException("Invalid Windows file offer")
        val chunkSize = offer.optInt("maxChunkBytes", LEGACY_CHUNK_SIZE).coerceIn(LEGACY_CHUNK_SIZE, TRANSFER_CHUNK_SIZE)
        val compactChunks = offer.optBoolean("compactChunks")
        val chunkContext = "AirBridge/chunk/v2:$id".toByteArray()
        val canResume = offer.optBoolean("resume", false)
        val negotiated = canResume && offer.optBoolean("autoResume")
        val resumeOnly = offer.optBoolean("resumeOnly")
        val identity = "$name:$size:$expectedHash"
        val checkpoint = savedReceive.getAndSet(null)
        val resume = canResume && checkpoint != null && checkpoint.identity == identity &&
            checkpoint.expires > android.os.SystemClock.elapsedRealtime() &&
            checkpoint.partial.isFile && checkpoint.partial.length() in 1..size
        val approved = checkpoint?.takeIf { resume && resumeOnly && negotiated && it.id == id }?.destination
        if (resumeOnly && approved == null) {
            checkpoint?.let(::deleteCheckpoint)
            writeEncrypted(writer, key, JSONObject().put("version", 1).put("type", "transfer.reject").put("id", id).toString())
            return
        }
        if (!resume) checkpoint?.let(::deleteCheckpoint)
        else if (approved == null) checkpoint?.destination?.let(::deleteDestination)
        var partial = checkpoint?.partial?.takeIf { resume }
        val automatic = if (resume) approved else getSharedPreferences("airbridge",0).getString("auto_folder",null)?.let { value ->
            runCatching {
                val tree=Uri.parse(value)
                val parent=android.provider.DocumentsContract.buildDocumentUriUsingTree(tree,android.provider.DocumentsContract.getTreeDocumentId(tree))
                android.provider.DocumentsContract.createDocument(contentResolver,parent,"application/octet-stream",name.substringAfterLast('/' ).take(160))
            }.getOrNull()
        }
        val decision = if(automatic!=null) TransferDecision(id,automatic) else {
            notifyFileOffer(id, name, size)
            transferDecisions.poll(2,TimeUnit.MINUTES)
        }
        if (decision == null || decision.id != id || decision.destination == null) {
            partial?.delete()
            writeEncrypted(writer, key, JSONObject().put("version", 1).put("type", "transfer.reject").put("id", id).toString())
            updateNotification("File offer declined or expired")
            return
        }
        transferActive = true
        cancellationRequested = false
        updateNotification("Receiving $name from Windows")
        val resumeOffset = partial?.length() ?: 0L
        var received = resumeOffset
        var complete = false
        var interrupted = false
        try {
            val stage = if (canResume) partial ?: java.io.File.createTempFile("airbridge-receive-", ".part", cacheDir) else null
            partial = stage
            val digest = MessageDigest.getInstance("SHA-256")
            if (resumeOffset > 0) checkNotNull(stage).inputStream().use { hashPrefix(it, resumeOffset, digest) }
            val prefix = if (resumeOffset > 0) {
                val prefixDigest = MessageDigest.getInstance("SHA-256")
                checkNotNull(stage).inputStream().use { hashPrefix(it, resumeOffset, prefixDigest) }
                prefixDigest.digest().hex()
            } else ""
            val output = if (stage != null) java.io.FileOutputStream(stage, resume)
                else contentResolver.openOutputStream(decision.destination, "wt") ?: throw IOException("Could not open the selected save location")
            output.use { fileOut ->
                try {
                    writeEncrypted(writer, key, JSONObject().put("version", 1).put("type", "transfer.accept").put("id", id)
                        .put("offset", resumeOffset).put("prefix", prefix).put("autoResume", negotiated).put("maxChunkBytes", chunkSize).put("compactChunks", compactChunks).toString())
                } catch (error: IOException) {
                    interrupted = resumeOffset > 0
                    throw error
                }
                val meter = TransferMeter()
                var nextProgress = 0L
                var sequence = 0
                while (true) {
                    val frame = try {
                        reader.readLine()
                    } catch (_: java.net.SocketException) {
                        null
                    } catch (_: java.net.SocketTimeoutException) {
                        null
                    }
                    if (frame == null) {
                        interrupted = true
                        throw IOException("Windows disconnected during file transfer")
                    }
                    val compact = frame.startsWith('!')
                    if (compact && !compactChunks) throw IOException("Compact chunks were not negotiated")
                    val body = if (compact) JSONObject() else JSONObject(decryptFrame(frame, key))
                    if (!compact && body.optString("id") != id) throw IOException("Windows changed file transfer ID")
                    when (if (compact) "transfer.chunk" else body.optString("type")) {
                        "transfer.wait" -> if (!negotiated) throw IOException("Unexpected pause message")
                        "transfer.chunk" -> {
                            val bytes: ByteArray
                            val start: Int
                            if (compact) {
                                bytes = readCompactChunk(frame, key, chunkContext, sequence, chunkSize)
                                start = 4
                            } else {
                                if (body.optInt("sequence", -1) != sequence) throw IOException("Invalid file chunk sequence")
                                bytes = Base64.decode(body.getString("data"), Base64.NO_WRAP)
                                start = 0
                            }
                            sequence++
                            val count = bytes.size - start
                            if (count !in 1..chunkSize || count.toLong() > size - received) throw IOException("Invalid file chunk size")
                            fileOut.write(bytes, start, count)
                            digest.update(bytes, start, count)
                            received += count
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (now >= nextProgress || received == size) {
                                nextProgress = now + 250
                                meter.report("Receiving " + name, received, size, resumeOffset)
                                updateNotification("Receiving $name: ${formatTransferProgress(received, size)}")
                            }
                        }
                        "transfer.complete" -> {
                            val expected = runCatching { expectedHash.chunked(2).map { it.toInt(16).toByte() }.toByteArray() }.getOrElse { throw IOException("Invalid SHA-256 in file offer") }
                            if (received != size || body.optLong("size", -1) != size || !MessageDigest.isEqual(expected, digest.digest())) throw IOException("File size or SHA-256 check failed")
                            fileOut.flush()
                            if (stage != null) {
                                val target = contentResolver.openOutputStream(decision.destination, "wt")
                                    ?: throw IOException("Could not open the selected save location")
                                target.use { dest -> stage.inputStream().use { it.copyTo(dest) } }
                            }
                            complete = true
                            writeEncrypted(writer, key, JSONObject().put("version", 1).put("type", "transfer.complete_ack").put("id", id).toString())
                            TransferMeter.live.value = null
                            transferActive = false
                            updateNotification("Connected to Windows")
                            notifyTransferComplete(sent = false, name = name, size = size, uri=decision.destination)
                            return
                        }
                        "transfer.cancel" -> throw IOException("Windows cancelled the file transfer")
                        else -> throw IOException("Unexpected file transfer message")
                    }
                }
            }
        } finally {
            TransferMeter.live.value = null
            transferActive = false
            val stage = partial
            if (stage != null && interrupted && !cancellationRequested && !stopping && received > 0) {
                val saved = SavedReceive(identity, android.os.SystemClock.elapsedRealtime() + CHECKPOINT_TTL_MS, id,
                    if (negotiated) decision.destination else null, stage)
                savedReceive.getAndSet(saved)?.let(::deleteCheckpoint)
                if ((stopping || cancellationRequested) && savedReceive.compareAndSet(saved, null)) {
                    deleteCheckpoint(saved)
                } else {
                    android.os.Handler(mainLooper).postDelayed({
                        if (savedReceive.compareAndSet(saved, null)) deleteCheckpoint(saved)
                    }, CHECKPOINT_TTL_MS)
                }
                if (saved.destination == null) deleteDestination(decision.destination)
            } else {
                stage?.delete()
                if (!complete) deleteDestination(decision.destination)
            }
        }
    }

    private data class SavedReceive(
        val identity: String,
        val expires: Long,
        val id: String,
        val destination: Uri?,
        val partial: java.io.File
    )
    private val savedReceive = java.util.concurrent.atomic.AtomicReference<SavedReceive?>()
    @Volatile private var stopping = false

    private fun deleteDestination(uri: Uri) {
        runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }
    }

    private fun deleteCheckpoint(saved: SavedReceive) {
        saved.partial.delete()
        saved.destination?.let(::deleteDestination)
    }
    private fun hashPrefix(input: java.io.InputStream, length: Long, digest: MessageDigest) {
        var remaining = length
        val buffer = ByteArray(64 * 1024)
        while (remaining > 0) {
            val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (count <= 0) throw IOException("Unexpected end of saved data")
            digest.update(buffer, 0, count)
            remaining -= count
        }
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    private fun notifyFileOffer(id: String, name: String, size: Long) {
        val open = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_INCOMING_TRANSFER_ID, id).putExtra(EXTRA_INCOMING_TRANSFER_NAME, name)
        val pending = PendingIntent.getActivity(this, id.hashCode(), open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val preferences = getSharedPreferences("airbridge", MODE_PRIVATE)
        val manager = getSystemService(NotificationManager::class.java)
        val notificationId = preferences.getInt("incoming_offer_notification_id", 5100) + 1
        val badgeCount = manager.activeNotifications.count { it.notification.channelId == TRANSFER_CHANNEL } + 1
        preferences.edit().putInt("incoming_offer_notification_id", notificationId).apply()
        val notification = Notification.Builder(this, TRANSFER_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_airbridge)
            .setContentTitle("Incoming file from Windows")
            .setContentText("$name · ${formatTransferSize(size)} · tap to choose where to save")
            .setContentIntent(pending)
            .setNumber(badgeCount)
            .setAutoCancel(true)
            .build()
        manager.notify(notificationId, notification)
    }

    private fun applyRemoteClipboard(incoming: JSONObject) {
        if (!getSharedPreferences("airbridge", MODE_PRIVATE).getBoolean("clipboard_receive", false)) return
        val text = incoming.optString("text")
        if (text.length <= 64 * 1024) {
            val hash = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }
            getSharedPreferences("airbridge", MODE_PRIVATE).edit().putString("android_clipboard_last_sent_hash", hash).apply()
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("AirBridge", text))
            TransferMeter.clipboardPreview.value = text.take(240)
        }
    }

    private class FrameReader(private val source: java.io.Reader) {
        private val buffer = CharArray(32 * 1024)
        private val line = StringBuilder()
        private var cursor = 0
        private var limit = 0

        fun readLine(): String? {
            line.setLength(0)
            while (true) {
                if (cursor == limit) {
                    limit = source.read(buffer)
                    if (limit < 0) {
                        cursor = 0
                        limit = 0
                        return null
                    }
                    cursor = 0
                }
                var end = cursor
                while (end < limit && buffer[end] != '\n') end++
                if (line.length + end - cursor > 512 * 1024) throw IOException("Peer message exceeded the frame limit")
                line.append(buffer, cursor, end - cursor)
                cursor = if (end < limit) end + 1 else end
                if (end < limit) return line.toString().trimEnd('\r')
            }
        }
    }

    private fun writeCompactChunk(writer: java.io.BufferedWriter, key: ByteArray, context: ByteArray, sequence: Int, data: ByteArray, count: Int) {
        val plain = java.nio.ByteBuffer.allocate(4 + count).putInt(sequence).put(data, 0, count).array()
        val nonce = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(context)
        writeLine(writer, "!" + Base64.encodeToString(nonce + cipher.doFinal(plain), Base64.NO_WRAP))
    }

    private fun readCompactChunk(line: String, key: ByteArray, context: ByteArray, sequence: Int, chunkSize: Int): ByteArray {
        val frame = Base64.decode(line.substring(1), Base64.NO_WRAP)
        if (frame.size !in 33..(chunkSize + 32)) throw IOException("Invalid compact chunk length")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, frame, 0, 12))
        cipher.updateAAD(context)
        val plain = cipher.doFinal(frame, 12, frame.size - 12)
        if (java.nio.ByteBuffer.wrap(plain).int != sequence) throw IOException("Invalid file chunk sequence")
        return plain
    }

    private fun readEncrypted(reader: FrameReader, key: ByteArray): String? =
        reader.readLine()?.let { decryptFrame(it, key) }

    private fun decryptFrame(line: String, key: ByteArray): String {
        val frame = JSONObject(line)
        if (frame.optString("type") != "secure") throw IOException("Encrypted message required")
        val bytes = Base64.decode(frame.getString("data"), Base64.NO_WRAP)
        if (bytes.size < 28) throw IOException("Encrypted message is too short")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        cipher.updateAAD("AirBridge/v1".toByteArray())
        return String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)))
    }

    private fun stopDiscovery(listener: NsdManager.DiscoveryListener) {
        try { nsd?.stopServiceDiscovery(listener) } catch (_: Exception) {}
    }

    private fun openAppFromStatus(): PendingIntent {
        val open = Intent(this, MainActivity::class.java)
            .setAction("app.airbridge.OPEN_STATUS")
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun updateNotification(message: String) {
        getSharedPreferences("airbridge", MODE_PRIVATE).edit().putString("connection_status", message).apply()
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_airbridge)
            .setContentTitle("AirBridge is active")
            .setContentIntent(openAppFromStatus())
            .setContentText(message)
            .setOngoing(true)
        if (transferActive) {
            val cancel = Intent(this, AirBridgeService::class.java).setAction(ACTION_CANCEL_TRANSFER)
            val pending = PendingIntent.getService(this, 4102, cancel, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            notification.addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "Cancel transfer", pending).build())
        }
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification.build())
    }

    private fun recordTransfer(label:String,uri:Uri,outgoing:Boolean) {
        val row=JSONObject().put("label",java.text.DateFormat.getDateTimeInstance().format(java.util.Date())+" · "+label).put("uri",uri.toString()).put("outgoing",outgoing).toString()
        android.os.Handler(mainLooper).post {
            val prefs=getSharedPreferences("airbridge",MODE_PRIVATE)
            val old=org.json.JSONArray(prefs.getString("history","[]"))
            val rows=(listOf(row)+List(old.length()){old.getString(it)}).take(10)
            prefs.edit().putString("history",org.json.JSONArray(rows).toString()).apply()
            TransferMeter.recent.value=rows
        }
    }

    private fun notifyTransferComplete(sent: Boolean, name: String, size: Long, uri:Uri) {
        val title = if (sent) "File sent to Windows" else "File received from Windows"
        val detail = "$name · ${formatTransferSize(size)}"
        recordTransfer("$title · $detail",uri,sent)
        val eventId = System.currentTimeMillis()
        val preferences = getSharedPreferences("airbridge", MODE_PRIVATE)
        val manager = getSystemService(NotificationManager::class.java)
        val badgeCount = manager.activeNotifications.count { it.notification.channelId == TRANSFER_CHANNEL } + 1
        val notificationId = preferences.getInt("transfer_notification_id", 4200) + 1
        preferences.edit()
            .putString("transfer_event", "$title: $detail")
            .putLong("transfer_event_id", eventId)
            .putInt("transfer_notification_id", notificationId)
            .apply()
        val open = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pending = PendingIntent.getActivity(this, eventId.toInt(), open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, TRANSFER_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_airbridge)
            .setContentTitle(title)
            .setContentText(detail)
            .setStyle(Notification.BigTextStyle().bigText(detail))
            .setContentIntent(pending)
            .setCategory(Notification.CATEGORY_STATUS)
            .setNumber(badgeCount)
            .setAutoCancel(true)
            .build()
        manager.notify(notificationId, notification)
    }

    @Suppress("MissingPermission")
    private fun startBle() {
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) return
        val adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter ?: return
        if (!adapter.isEnabled) return
        val data = AdvertiseData.Builder().addServiceUuid(ParcelUuid(AIRBRIDGE_UUID)).setIncludeDeviceName(false).build()
        advertiser = object : AdvertiseCallback() { override fun onStartFailure(errorCode: Int) {} }
        adapter.bluetoothLeAdvertiser?.startAdvertising(AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER).setConnectable(false).setTimeout(0).setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_LOW).build(), data, advertiser)
        scanner = object : ScanCallback() { override fun onScanResult(callbackType: Int, result: ScanResult) {} }
        adapter.bluetoothLeScanner?.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build(), scanner)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_PAUSE_SEND) {
            if (TransferMeter.canPauseSend.value) TransferMeter.sendPaused.value = !TransferMeter.sendPaused.value
            return START_STICKY
        }
        if (intent?.action == ACTION_CANCEL_TRANSFER) {
            cancellationRequested = true
            savedReceive.getAndSet(null)?.let(::deleteCheckpoint)
            TransferMeter.live.value = null
            transferActive = false
            synchronized(queueGate) {
                retryOffer = null
                outgoingFiles.clear()
                updateQueue()
            }
            transferDecisions.clear()
            transferDecisions.offer(TransferDecision("", null))
            runCatching { activeSocket?.close() }
            updateNotification("Transfer canceled; reconnecting")
            return START_STICKY
        }
        if (intent?.action == ACTION_SEND_CLIPBOARD) {
            val text = intent.getStringExtra(EXTRA_CLIPBOARD_TEXT)
            if (!text.isNullOrEmpty() && text.length <= 64 * 1024) {
                val hash = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }
                getSharedPreferences("airbridge", MODE_PRIVATE).edit().putString("android_clipboard_last_sent_hash", hash).apply()
                TransferMeter.clipboardPreview.value = text.take(240)
                outgoingClipboard.offer(text)
            }
        }
        synchronized(queueGate) {
            when (intent?.action) {
                ACTION_PAUSE_QUEUE -> TransferMeter.queuePaused.value = !TransferMeter.queuePaused.value
                ACTION_REMOVE_QUEUED -> {
                    val id = intent.getStringExtra(EXTRA_QUEUE_ID)
                    if (id != null) {
                        if (retryOffer?.queueId == id) retryOffer = null
                        else outgoingFiles.removeIf { it.queueId == id }
                        updateQueue()
                    }
                }
                ACTION_CLEAR_QUEUE -> {
                    retryOffer = null
                    outgoingFiles.clear()
                    updateQueue()
                }
            }
        }
        if (intent?.action == ACTION_SEND_FILE) {
            val uri = intent.getStringExtra(EXTRA_FILE_URI)?.let(Uri::parse)
            val name = intent.getStringExtra(EXTRA_FILE_NAME)
            val size = intent.getLongExtra(EXTRA_FILE_SIZE, -1)
            if (uri != null && !name.isNullOrBlank() && size >= 0) synchronized(queueGate) {
                outgoingFiles.offer(PendingFile(uri, name, size))
                updateQueue()
            }
        }
        if (intent?.action == ACTION_DECIDE_TRANSFER) {
            val id = intent.getStringExtra(EXTRA_INCOMING_TRANSFER_ID)
            val uri = intent.getStringExtra(EXTRA_DESTINATION_URI)?.let(Uri::parse)
            if (id != null) transferDecisions.offer(TransferDecision(id, uri))
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopping = true
        TransferMeter.connected.value = false
        savedReceive.getAndSet(null)?.let(::deleteCheckpoint)
        synchronized(queueGate) {
            retryOffer = null
            outgoingFiles.clear()
            updateQueue()
            TransferMeter.queuePaused.value = false
        }
        runCatching { activeSocket?.close() }
        getSharedPreferences("airbridge", MODE_PRIVATE).edit().putString("connection_status", "Not connected").apply()
        if (Build.VERSION.SDK_INT < 31 || checkSelfPermission(android.Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED) {
            val adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
            advertiser?.let { adapter?.bluetoothLeAdvertiser?.stopAdvertising(it) }
            scanner?.let { adapter?.bluetoothLeScanner?.stopScan(it) }
        }
        discoveryHandler.removeCallbacksAndMessages(null)
        discovery?.let { stopDiscovery(it) }
        discovery = null
        executor.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_SEND_CLIPBOARD = "app.airbridge.SEND_CLIPBOARD"
        const val EXTRA_CLIPBOARD_TEXT = "clipboard_text"
        const val ACTION_PAUSE_SEND = "app.airbridge.PAUSE_SEND"
        const val ACTION_PAUSE_QUEUE = "app.airbridge.PAUSE_QUEUE"
        const val ACTION_CLEAR_QUEUE = "app.airbridge.CLEAR_QUEUE"
        const val ACTION_REMOVE_QUEUED = "app.airbridge.REMOVE_QUEUED"
        const val EXTRA_QUEUE_ID = "queue_id"
        const val ACTION_SEND_FILE = "app.airbridge.SEND_FILE"
        const val EXTRA_FILE_URI = "file_uri"
        const val EXTRA_FILE_NAME = "file_name"
        const val EXTRA_FILE_SIZE = "file_size"
        const val ACTION_DECIDE_TRANSFER = "app.airbridge.DECIDE_TRANSFER"
        const val EXTRA_INCOMING_TRANSFER_ID = "incoming_transfer_id"
        const val EXTRA_INCOMING_TRANSFER_NAME = "incoming_transfer_name"
        const val EXTRA_DESTINATION_URI = "destination_uri"
        private const val CHANNEL = "airbridge_connection_v2"
        private const val TRANSFER_CHANNEL = "airbridge_file_transfers_alert_v3"
        private const val CHECKPOINT_TTL_MS = 600_000L
        private const val LEGACY_CHUNK_SIZE = 32 * 1024
        private const val TRANSFER_CHUNK_SIZE = 128 * 1024
        private const val NOTIFICATION_ID = 4101
        const val ACTION_CANCEL_TRANSFER = "app.airbridge.CANCEL_TRANSFER"
    }
}

private enum class TransferUnit(val scale: Double) {
    B(1.0), KB(1_000.0), MB(1_000_000.0), GB(1_000_000_000.0)
}

private fun transferUnit(bytes: Long) = when {
    bytes >= 1_000_000_000 -> TransferUnit.GB
    bytes >= 1_000_000 -> TransferUnit.MB
    bytes >= 1_000 -> TransferUnit.KB
    else -> TransferUnit.B
}

private fun formatTransferSize(bytes: Long): String {
    val unit = transferUnit(bytes)
    val number = java.text.DecimalFormat("#,##0.##")
    return "${number.format(bytes / unit.scale)} ${unit.name}"
}

private fun formatTransferProgress(done: Long, total: Long): String {
    val unit = transferUnit(total)
    val number = java.text.DecimalFormat("#,##0.##")
    return "${number.format(done / unit.scale)} / ${number.format(total / unit.scale)} ${unit.name}"
}

internal class TransferMeter {
    companion object {
        val connected = androidx.compose.runtime.mutableStateOf(false)
        val live = androidx.compose.runtime.mutableStateOf<Pair<Float,String>?>(null)
        val queueItems = androidx.compose.runtime.mutableStateOf(emptyList<QueuedFileView>())
        val clipboardPreview = androidx.compose.runtime.mutableStateOf<String?>(null)
        val canPauseSend = androidx.compose.runtime.mutableStateOf(false)
        val sendPaused = androidx.compose.runtime.mutableStateOf(false)
        val queuePaused = androidx.compose.runtime.mutableStateOf(false)
        val recent = androidx.compose.runtime.mutableStateOf(emptyList<String>())
    }
    private val start = android.os.SystemClock.elapsedRealtime()
    private var next = 0L
    fun report(name:String, done:Long, total:Long, offset:Long = 0) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now < next && done != total) return
        next = now + 240
        if (done <= offset || total <= 0) return
        val rate = (done-offset) * 1000.0 / (now-start).coerceAtLeast(1)
        val progress = "%s · %d%% · %s · %.2f MB/s · ~%.0f s left".format(name, done*100/total, formatTransferProgress(done, total), rate/1e6, (total-done)/rate)
        val label = if (offset > 0) progress + " · resumed at " + formatTransferSize(offset) else progress
        live.value = (done.toFloat()/total).coerceIn(0f,1f) to label
    }
}