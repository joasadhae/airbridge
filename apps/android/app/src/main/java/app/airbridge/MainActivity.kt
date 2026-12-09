package app.airbridge

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.input.nestedscroll.nestedScroll
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    private lateinit var filePicker: ActivityResultLauncher<Array<String>>
    private lateinit var saveLocationPicker: ActivityResultLauncher<String>
    private var status by mutableStateOf("AirBridge is stopped")
    private var connectionStatus by mutableStateOf("Not connected")
    private var pairingCode by mutableStateOf("")
    private var paired by mutableStateOf(false)
    private var backgroundEnabled by mutableStateOf(false)
    private var clipboardReceive by mutableStateOf(false)
    private var clipboardAutoSend by mutableStateOf(false)
    private var incomingTransferId by mutableStateOf<String?>(null)
    private var incomingTransferName by mutableStateOf("")
    private var lastTransferEventId = 0L

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val transferId = intent.getStringExtra(AirBridgeService.EXTRA_INCOMING_TRANSFER_ID) ?: return
        setIntent(intent)
        incomingTransferName = intent.getStringExtra(AirBridgeService.EXTRA_INCOMING_TRANSFER_NAME) ?: "file"
        incomingTransferId = transferId
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val preferences = getSharedPreferences("airbridge", MODE_PRIVATE)
        lastTransferEventId = preferences.getLong("transfer_event_id", 0L)
        paired = PairingStore.load(this) != null
        backgroundEnabled = preferences.getBoolean("background_enabled", false)
        connectionStatus = preferences.getString("connection_status", "Not connected") ?: "Not connected"
        clipboardReceive = preferences.getBoolean("clipboard_receive", false)
        clipboardAutoSend = preferences.getBoolean("clipboard_auto_send", false)
        filePicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> uris.forEach(::queueFile) }
        saveLocationPicker = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            val id = incomingTransferId
            if (id != null && uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                } catch (_: SecurityException) {
                    runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
                }
                startService(Intent(this, AirBridgeService::class.java).setAction(AirBridgeService.ACTION_DECIDE_TRANSFER)
                    .putExtra(AirBridgeService.EXTRA_INCOMING_TRANSFER_ID, id)
                    .putExtra(AirBridgeService.EXTRA_DESTINATION_URI, uri.toString()))
                status = "Accepting ${incomingTransferName}…"
            } else if (id != null) declineIncomingTransfer(id)
            incomingTransferId = null
        }
        incomingTransferId = intent?.getStringExtra(AirBridgeService.EXTRA_INCOMING_TRANSFER_ID)
        incomingTransferName = intent?.getStringExtra(AirBridgeService.EXTRA_INCOMING_TRANSFER_NAME) ?: "file"
        val history = org.json.JSONArray(getSharedPreferences("airbridge", MODE_PRIVATE).getString("history","[]"))
        TransferMeter.recent.value = List(history.length()){history.getString(it)}
        if(savedInstanceState == null && intent.action in listOf(Intent.ACTION_SEND,Intent.ACTION_SEND_MULTIPLE)) {
            val streams = if(intent.action == Intent.ACTION_SEND_MULTIPLE) intent.getParcelableArrayListExtra<android.net.Uri>(Intent.EXTRA_STREAM).orEmpty()
                else listOfNotNull(intent.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM))
            val shared = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            android.app.AlertDialog.Builder(this).setTitle("Send to paired Windows PC?")
                .setMessage(if(streams.isEmpty()) shared?.take(200) else "Send ${streams.size} file(s)")
                .setNegativeButton("Cancel",null).setPositiveButton("Send"){_,_ ->
                    if(streams.isNotEmpty()) streams.filter { it.scheme=="content" }.forEach { uri ->
                        runCatching { queueFile(uri) }.onFailure { status="Cannot read shared file" }
                    } else if(!shared.isNullOrBlank() && shared.length<=65536 && backgroundEnabled)
                        startService(Intent(this,AirBridgeService::class.java).setAction(AirBridgeService.ACTION_SEND_CLIPBOARD).putExtra(AirBridgeService.EXTRA_CLIPBOARD_TEXT,shared))
                    else status="Enable discovery and share up to 64 KB of text."
                }.show()
        }
        setContent {
            AirBridgeTheme {
                LaunchedEffect(Unit) {
                    while (true) {
                        val prefs = getSharedPreferences("airbridge", MODE_PRIVATE)
                        backgroundEnabled = prefs.getBoolean("background_enabled", false)
                        connectionStatus = prefs.getString("connection_status", "Not connected") ?: "Not connected"
                        val transferEventId = prefs.getLong("transfer_event_id", 0L)
                        if (transferEventId > lastTransferEventId) {
                            lastTransferEventId = transferEventId
                            status = prefs.getString("transfer_event", "File transfer complete") ?: "File transfer complete"
                        }
                        delay(1200)
                    }
                }
                AirBridgeHome(
                    status = status,
                    connectionStatus = connectionStatus,
                    paired = paired,
                    backgroundEnabled = backgroundEnabled,
                    pairingCode = pairingCode,
                    onPairingCodeChange = { pairingCode = it.filter(Char::isDigit).take(8) },
                    onPair = { savePairingCode() },
                    scan = {
                        com.google.mlkit.vision.codescanner.GmsBarcodeScanning.getClient(this).startScan()
                            .addOnSuccessListener { result ->
                                val raw=result.rawValue.orEmpty()
                                when {
                                    raw.matches(Regex("airbridge:v2:[A-Za-z0-9+/]{43}=")) -> {
                                        val token = android.util.Base64.decode(raw.substringAfter("airbridge:v2:"), android.util.Base64.NO_WRAP)
                                        savePairingSecret(byteArrayOf(PairingStore.QR_MARKER) + token)
                                    }
                                    raw.matches(Regex("airbridge:v1:[0-9]{8}")) -> pairingCode = raw.takeLast(8)
                                    else -> status = "Invalid AirBridge QR code"
                                }
                            }.addOnFailureListener { status="Scanner unavailable. Enter the code manually." }
                    },
                    clipboardReceive = clipboardReceive,
                    onClipboardReceive = {
                        clipboardReceive = it
                        getSharedPreferences("airbridge", MODE_PRIVATE).edit().putBoolean("clipboard_receive", it).apply()
                    },
                    clipboardAutoSend = clipboardAutoSend,
                    onClipboardAutoSend = { enabled ->
                        clipboardAutoSend = enabled
                        val prefs = getSharedPreferences("airbridge", MODE_PRIVATE).edit().putBoolean("clipboard_auto_send", enabled)
                        if (enabled) prefs.putString("android_clipboard_last_sent_hash", currentClipboardText()?.let(::clipboardHash))
                        prefs.apply()
                    },
                    onManualClipboardSend = { captureClipboard() },
                    onRetry = { uri -> runCatching { queueFile(uri) }.onFailure { status="Select the file again to restore access."; filePicker.launch(arrayOf("*/*")) } },
                    onSendFile = { filePicker.launch(arrayOf("*/*")) },
                    onStart = { startDiscovery() },
                    onStop = {
                        stopService(Intent(this, AirBridgeService::class.java))
                        getSharedPreferences("airbridge", MODE_PRIVATE).edit().putBoolean("background_enabled", false).apply()
                        backgroundEnabled = false
                        status = "AirBridge is stopped"
                    },
                    onForget = {
                        stopService(Intent(this, AirBridgeService::class.java))
                        getSharedPreferences("airbridge",0).edit().remove("auto_folder").apply()
                        PairingStore.clear(this)
                        getSharedPreferences("airbridge", MODE_PRIVATE).edit().putBoolean("background_enabled", false).apply()
                        paired = false
                        backgroundEnabled = false
                        status = "Pairing cleared. Enter the Windows code to pair again."
                    },
                    incomingTransferName = incomingTransferName,
                    incomingTransferPending = incomingTransferId != null,
                    onAcceptIncoming = { saveLocationPicker.launch(incomingTransferName) },
                    onDeclineIncoming = { incomingTransferId?.let(::declineIncomingTransfer); incomingTransferId = null }
                )
            }
        }
        if (backgroundEnabled) window.decorView.post { startDiscovery() }
    }

    private fun savePairingCode() {
        val normalized = pairingCode.trim().replace(" ", "")
        if (!normalized.matches(Regex("[0-9]{8}"))) {
            status = "Enter the 8-digit code shown in Windows."
            return
        }
        savePairingSecret(normalized.toByteArray(Charsets.US_ASCII))
    }

    private fun savePairingSecret(secret: ByteArray) {
        getSharedPreferences("airbridge",0).edit().remove("auto_folder").apply()
        PairingStore.save(this, secret)
        paired = true
        pairingCode = ""
        status = "Pairing details saved. Start background discovery in Settings to connect."
        if (getSharedPreferences("airbridge", MODE_PRIVATE).getBoolean("background_enabled", false)) {
            stopService(Intent(this, AirBridgeService::class.java))
            startServiceNow()
        }
    }

    private fun startDiscovery() {
        if (PairingStore.load(this) == null) {
            status = "Pair Windows first by entering its pairing code."
            return
        }
        val permissions = buildList {
            if (Build.VERSION.SDK_INT >= 31) addAll(listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT))
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (permissions.isNotEmpty()) { requestPermissions(permissions.toTypedArray(), 42); return }
        startServiceNow()
    }

    private fun captureClipboard() {
        if (!getSharedPreferences("airbridge", MODE_PRIVATE).getBoolean("background_enabled", false)) {
            status = "Start background discovery before sending clipboard text."
            return
        }
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        if (!clipboard.hasPrimaryClip() || clipboard.primaryClip?.itemCount == 0) {
            status = "Android clipboard is empty."
            return
        }
        val text = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
        if (text.isNullOrEmpty()) {
            status = "Clipboard does not contain text."
            return
        }
        if (text.length > 64 * 1024) {
            status = "Clipboard text is too large (64 KB maximum)."
            return
        }
        startService(Intent(this, AirBridgeService::class.java).setAction(AirBridgeService.ACTION_SEND_CLIPBOARD).putExtra(AirBridgeService.EXTRA_CLIPBOARD_TEXT, text))
        getSharedPreferences("airbridge", MODE_PRIVATE).edit().putString("android_clipboard_last_sent_hash", clipboardHash(text)).apply()
        status = "Clipboard text queued for the paired Windows device."
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) autoSendChangedClipboard()
    }

    private fun autoSendChangedClipboard() {
        if (!clipboardAutoSend || !getSharedPreferences("airbridge", MODE_PRIVATE).getBoolean("background_enabled", false)) return
        val text = currentClipboardText() ?: return
        val hash = clipboardHash(text)
        val prefs = getSharedPreferences("airbridge", MODE_PRIVATE)
        if (hash == prefs.getString("android_clipboard_last_sent_hash", null)) return
        prefs.edit().putString("android_clipboard_last_sent_hash", hash).apply()
        startService(Intent(this, AirBridgeService::class.java).setAction(AirBridgeService.ACTION_SEND_CLIPBOARD).putExtra(AirBridgeService.EXTRA_CLIPBOARD_TEXT, text))
        status = "Changed clipboard text queued for Windows."
    }

    private fun currentClipboardText(): String? {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        if (!clipboard.hasPrimaryClip() || clipboard.primaryClip?.itemCount == 0) return null
        val text = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() ?: return null
        return text.takeIf { it.isNotEmpty() && it.length <= 64 * 1024 }
    }

    private fun clipboardHash(text: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun queueFile(uri: android.net.Uri) {
        if (!getSharedPreferences("airbridge", MODE_PRIVATE).getBoolean("background_enabled", false)) {
            status = "Start background discovery before sending files."
            return
        }
        try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: SecurityException) {}
        var name = "file"
        var size = -1L
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIndex >= 0) name = cursor.getString(nameIndex) ?: name
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
            }
        }
        if (size < 0) {
            status = "File size is unavailable."
            return
        }
        startService(Intent(this, AirBridgeService::class.java).setAction(AirBridgeService.ACTION_SEND_FILE)
            .putExtra(AirBridgeService.EXTRA_FILE_URI, uri.toString())
            .putExtra(AirBridgeService.EXTRA_FILE_NAME, name)
            .putExtra(AirBridgeService.EXTRA_FILE_SIZE, size))
        status = "File queued. Accept it in the Windows app when prompted."
    }

    private fun declineIncomingTransfer(id: String) {
        startService(Intent(this, AirBridgeService::class.java).setAction(AirBridgeService.ACTION_DECIDE_TRANSFER)
            .putExtra(AirBridgeService.EXTRA_INCOMING_TRANSFER_ID, id))
        status = "File offer declined."
    }

    private fun startServiceNow() {
        getSharedPreferences("airbridge", MODE_PRIVATE).edit().putBoolean("background_enabled", true).apply()
        val service = Intent(this, AirBridgeService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(service) else startService(service)
        status = "Background discovery is running"
    }

    @Deprecated("Permission callback required for compatibility with the current activity setup")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 42 && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) startServiceNow()
        else status = "Required permissions were denied; background discovery is off"
    }
}

@Composable
private fun AirBridgeTheme(content: @Composable () -> Unit) {
    val dark = androidx.compose.foundation.isSystemInDarkTheme()
    val colors = if (dark) darkColorScheme(
        primary = Color(0xFF93B8FF), onPrimary = Color(0xFF102044),
        background = Color(0xFF07090F), surface = Color(0xED111625), surfaceVariant = Color(0xFF171E31),
        onBackground = Color(0xFFF3F4F6), onSurface = Color(0xFFF3F4F6), onSurfaceVariant = Color(0xFF9CA3AF),
        outline = Color(0xFF39476A)
    ) else lightColorScheme(
        primary = Color(0xFF365AE2), onPrimary = Color.White,
        background = Color(0xFFF6F8FA), surface = Color.White, surfaceVariant = Color(0xFFEEF2F6),
        onBackground = Color(0xFF111827), onSurface = Color(0xFF111827), onSurfaceVariant = Color(0xFF4B5563),
        outline = Color(0xFFD0D7DE)
    )
    MaterialTheme(colorScheme = colors, content = content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AirBridgeHome(
    status: String,
    connectionStatus: String,
    paired: Boolean,
    backgroundEnabled: Boolean,
    pairingCode: String,
    onPairingCodeChange: (String) -> Unit,
    scan: () -> Unit, onPair: () -> Unit,
    clipboardReceive: Boolean,
    onClipboardReceive: (Boolean) -> Unit,
    clipboardAutoSend: Boolean,
    onClipboardAutoSend: (Boolean) -> Unit,
    onManualClipboardSend: () -> Unit,
    onRetry: (android.net.Uri) -> Unit,
    onSendFile: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onForget: () -> Unit,
    incomingTransferName: String,
    incomingTransferPending: Boolean,
    onAcceptIncoming: () -> Unit,
    onDeclineIncoming: () -> Unit
) {
    var menuExpanded by remember { mutableStateOf(false) }
    var pairingMode by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("QR") }
    var transferFilter by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("All") }
    val connected = TransferMeter.connected.value
    var page by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("Home") }
    val headerMotion = TopAppBarDefaults.enterAlwaysScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(headerMotion.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                listOf("Home", "Transfers", "Pairing", "Settings").forEach { tab ->
                    NavigationBarItem(selected = page == tab, onClick = { page = tab },
                        icon = { NavigationSymbol(tab) },
                        label = { Text(tab) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = MaterialTheme.colorScheme.primary,
                            selectedTextColor = MaterialTheme.colorScheme.primary,
                            indicatorColor = MaterialTheme.colorScheme.primary.copy(alpha = .16f),
                            unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                        ))
                }
            }
        },
        topBar = {
            TopAppBar(
                scrollBehavior = headerMotion,
                title = {
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        AirBridgeMark(Modifier.size(32.dp))
                        Column {
                            Text(if (page == "Home") "AirBridge" else page, fontWeight = FontWeight.SemiBold, fontSize = 20.sp)
                            Text("LOCAL WI-FI COMPANION", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, letterSpacing = 1.sp)
                        }
                    }
                },
                actions = {
                    Box {
                        IconButton(onClick = { menuExpanded = true }) { Text("⋮", fontSize = 24.sp) }
                        DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                            DropdownMenuItem(text = { Text("Forget Windows") }, onClick = { menuExpanded = false; onForget() }, enabled = paired)
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
            )
        }
    ) { insets ->
        val scroll = rememberScrollState()
        LaunchedEffect(page) { scroll.scrollTo(0) }
        val base = MaterialTheme.colorScheme.background
        Column(
            Modifier.fillMaxSize().background(Brush.linearGradient(listOf(MaterialTheme.colorScheme.surfaceVariant,base,base))).padding(insets).verticalScroll(scroll).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (page == "Pairing" || page == "Home") {
            if (!paired && page == "Home") {
                AirBridgeCard {
                    Text("Connect to your Windows PC", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text("Pair your devices to share files and clipboard text.")
                    AuroraButton(onClick = { page = "Pairing" }, enabled = true, modifier = Modifier.fillMaxWidth()) { Text("Set up pairing") }
                }
            } else if (!paired) {
                AirBridgeCard {
                    Text("Connect to your Windows PC", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text("Keep both devices on the same Wi-Fi. Scan the one-time QR code or use a temporary manual code from Windows.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        FilterChip(selected = pairingMode == "QR", onClick = { pairingMode = "QR" }, label = { Text("Scan QR") }, modifier = Modifier.weight(1f), colors = FilterChipDefaults.filterChipColors(selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = .18f), selectedLabelColor = MaterialTheme.colorScheme.primary))
                        FilterChip(selected = pairingMode == "Code", onClick = { pairingMode = "Code" }, label = { Text("8-digit code") }, modifier = Modifier.weight(1f), colors = FilterChipDefaults.filterChipColors(selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = .18f), selectedLabelColor = MaterialTheme.colorScheme.primary))
                    }
                    if (pairingMode == "QR") {
                        Text("Open Pairing on Windows and show the QR code.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        AuroraButton(onClick = scan, enabled = true, modifier = Modifier.fillMaxWidth()) { Text("Scan Windows QR code") }
                    } else {
                        OutlinedTextField(
                            value = pairingCode,
                            onValueChange = onPairingCodeChange,
                            label = { Text("8-digit pairing code") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp)
                        )
                        AuroraButton(onClick = onPair, enabled = pairingCode.length == 8, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Pair devices") }
                    }
                }
            } else if (page == "Home") {
                AirBridgeCard {
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.size(42.dp)) {
                            Box(contentAlignment = androidx.compose.ui.Alignment.Center) { Text("PC", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary, fontSize = 14.sp) }
                        }
                        Column(Modifier.weight(1f)) {
                            Text("Windows PC", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(if (connected) "Paired · Connected" else "Paired · Waiting for connection", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        SignalPill("Wi-Fi TCP", if (connected) "Connected" else "Waiting", if (connected) Color(0xFF15803D) else Color(0xFFB45309), Modifier.weight(1f))
                        SignalPill("BLE presence", "Not detected", Color(0xFF1D4ED8), Modifier.weight(1f))
                    }
                    Text(connectionStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    AuroraButton(onClick = onSendFile, enabled = backgroundEnabled,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Send files") }
                }
                AirBridgeCard {
                    PreferenceRow("Clipboard sync", "Send copied text when AirBridge is open.", clipboardAutoSend, onClipboardAutoSend)
                    Text("Android checks clipboard text while AirBridge is in front.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (!clipboardAutoSend) OutlinedButton(onClick = onManualClipboardSend, enabled = backgroundEnabled, modifier = Modifier.fillMaxWidth()) { Text("Send current clipboard") }
                }
                TransferMeter.live.value?.let { (fraction, label) ->
                    AirBridgeCard {
                        Text("Active transfer", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(label, style = MaterialTheme.typography.bodySmall)
                        androidx.compose.material3.LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                        TextButton(onClick = { page = "Transfers" }) { Text("View transfer") }
                    }
                }
            }
            }
            if ((page == "Home" || page == "Pairing") &&
                (connectionStatus.contains("rejected", true) ||
                    connectionStatus.startsWith("Retry:", true) ||
                    connectionStatus.contains("discovery failed", true))) {
                val pairingError = connectionStatus.contains("rejected", true)
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.errorContainer
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(if (pairingError) "Pairing needs attention" else "Connection needs attention",
                            style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onErrorContainer)
                        Text(if (pairingError) "Generate a fresh pairing code or QR code on Windows."
                            else "Check that both devices are on the same Wi-Fi network. AirBridge will keep trying.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer)
                        if (pairingError && paired) TextButton(onClick = { onForget(); page = "Pairing" }) { Text("Forget and pair again") }
                    }
                }
            }
            if (page == "Pairing" && paired) {
                AirBridgeCard {
                    Text("Windows PC", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(if (connected) "Paired · Connected" else "Paired · Waiting for connection")
                    Text("Use the menu to forget Windows and pair another computer.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (page == "Transfers" && !paired) {
                Text("Pair with Windows on the Pairing page to send files.")
            }
            if (page == "Transfers" && paired) {
                AirBridgeCard {
                    SectionHeading("Local file transfer", "SHA-256 VERIFIED")
                    AuroraButton(onClick = onSendFile, enabled = backgroundEnabled,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Send a file to Windows") }
                    if (transferFilter != "History") TransferMeter.live.value?.let { (fraction, label) ->
                        val smooth = androidx.compose.animation.core.animateFloatAsState(fraction, androidx.compose.animation.core.tween(210), label="Transfer progress")
                        Text(label)
                        androidx.compose.material3.LinearProgressIndicator(progress = { smooth.value }, modifier = Modifier.fillMaxWidth())
                        val context = androidx.compose.ui.platform.LocalContext.current
                        if (TransferMeter.canPauseSend.value) OutlinedButton(onClick = {
                            context.startService(Intent(context, AirBridgeService::class.java)
                                .setAction(AirBridgeService.ACTION_PAUSE_SEND))
                        }) { Text(if (TransferMeter.sendPaused.value) "Resume sending" else "Pause sending") }
                        OutlinedButton(onClick = {
                            context.startService(android.content.Intent(context, AirBridgeService::class.java)
                                .setAction(AirBridgeService.ACTION_CANCEL_TRANSFER))
                        }, modifier = Modifier.fillMaxWidth()) { Text("Cancel transfer and clear queue") }
                    }
                    val ctx = androidx.compose.ui.platform.LocalContext.current
                    val prefs = remember { ctx.getSharedPreferences("airbridge",0) }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        listOf("All", "Active", "History").forEach { filter ->
                            FilterChip(selected = transferFilter == filter, onClick = { transferFilter = filter }, label = { Text(filter) })
                        }
                    }
                    if (transferFilter != "History") {
                    Text("Send queue", style = MaterialTheme.typography.titleMedium)
                    val waiting = TransferMeter.queueNames.value
                    Text(if (waiting.isEmpty()) "No files waiting" else
                        "${waiting.size} waiting · " + waiting.take(3).joinToString(", ") +
                            if (waiting.size > 3) " …" else "")
                    Row {
                        TextButton(enabled = backgroundEnabled, onClick = {
                            ctx.startService(Intent(ctx, AirBridgeService::class.java)
                                .setAction(AirBridgeService.ACTION_PAUSE_QUEUE))
                        }) { Text(if (TransferMeter.queuePaused.value) "Resume queue" else "Pause queue") }
                        TextButton(enabled = backgroundEnabled && waiting.isNotEmpty(), onClick = {
                            ctx.startService(Intent(ctx, AirBridgeService::class.java)
                                .setAction(AirBridgeService.ACTION_CLEAR_QUEUE))
                        }) { Text("Clear waiting files") }
                    }
                    }
                    if (transferFilter != "Active") {
                    Text("Recent transfers", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    if(TransferMeter.recent.value.isEmpty()) Text("No recent transfers")
                    TransferMeter.recent.value.forEach { raw ->
                        val row=remember(raw){runCatching { org.json.JSONObject(raw) }.getOrNull()}
                        val label = row?.optString("label") ?: raw
                        val transferError = label.contains("interrupted", true) ||
                            label.contains("failed", true) || label.contains("declined", true)
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, if (transferError) MaterialTheme.colorScheme.error.copy(alpha = .5f) else MaterialTheme.colorScheme.outline),
                            color = MaterialTheme.colorScheme.surface
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                            ) {
                                Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface)
                                if (row != null && row.optString("uri").isNotBlank()) {
                                    val uri = android.net.Uri.parse(row.optString("uri"))
                                    if (row.optBoolean("outgoing")) {
                                        TextButton(onClick = { onRetry(uri) }) { Text(if (transferError) "Retry" else "Send again") }
                                    } else {
                                        TextButton(onClick = {
                                            runCatching {
                                                val open = Intent(Intent.ACTION_VIEW)
                                                    .setDataAndType(uri, ctx.contentResolver.getType(uri) ?: "*/*")
                                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                ctx.startActivity(Intent.createChooser(open, "Open with"))
                                            }.onFailure {
                                                android.widget.Toast.makeText(ctx, "File unavailable or access expired", android.widget.Toast.LENGTH_LONG).show()
                                            }
                                        }) { Text("Open") }
                                    }
                                }
                            }
                        }
                    }
                    if(TransferMeter.recent.value.isNotEmpty()) TextButton(onClick={
                        prefs.edit().remove("history").apply()
                        TransferMeter.recent.value=emptyList()
                    }) { Text("Clear history") }
                    }
                    Text("Send files to your paired Windows PC. The receiver approves each transfer.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    if (status.contains("File", ignoreCase = true) || status.contains("transfer", ignoreCase = true)) StatusNote(status)

                }

            }
            if (page == "Settings") {
                val settingsContext = androidx.compose.ui.platform.LocalContext.current
                val settingsPreferences = remember { settingsContext.getSharedPreferences("airbridge", android.content.Context.MODE_PRIVATE) }
                var startAfterReboot by remember { mutableStateOf(settingsPreferences.getBoolean("start_after_reboot", true)) }
                AirBridgeCard {
                    Text("Battery settings", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text("Allow background battery use so AirBridge can stay available when the screen locks.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = {
                        runCatching {
                            settingsContext.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                android.net.Uri.fromParts("package", settingsContext.packageName, null)))
                        }.onFailure {
                            android.widget.Toast.makeText(settingsContext, "Could not open app settings", android.widget.Toast.LENGTH_LONG).show()
                        }
                    }) { Text("Open app settings") }
                }
                AirBridgeCard {
                    PreferenceRow(
                        "Background connectivity",
                        if (backgroundEnabled) "Foreground service active" else "Keep AirBridge ready in the background",
                        backgroundEnabled,
                        { enabled -> if (enabled) onStart() else onStop() },
                        enabled = paired
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = .65f))
                    PreferenceRow("Start after device reboot", "Resume active background connectivity after a restart.",
                        startAfterReboot, { enabled ->
                            startAfterReboot = enabled
                            settingsPreferences.edit().putBoolean("start_after_reboot", enabled).apply()
                        })
                    if (status != "AirBridge is stopped" && !status.contains("File", true) && !status.contains("transfer", true)) StatusNote(status)
                }

                if (paired) AirBridgeCard {
                    Text("Receiving files", style = MaterialTheme.typography.titleMedium)
                    Text("Choose a folder to save incoming files from the paired PC automatically.")
                    val ctx = androidx.compose.ui.platform.LocalContext.current
                    val prefs = remember { ctx.getSharedPreferences("airbridge", android.content.Context.MODE_PRIVATE) }
                    var folder by remember { mutableStateOf(prefs.getString("auto_folder",null)) }
                    val picker = androidx.activity.compose.rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
                        if(uri!=null) runCatching {
                            ctx.contentResolver.takePersistableUriPermission(uri,3)
                            folder=uri.toString()
                            prefs.edit().putString("auto_folder",folder).apply()
                        }.onFailure { android.widget.Toast.makeText(ctx, "Could not use this folder. Choose another folder.", android.widget.Toast.LENGTH_LONG).show() }
                    }
                    if (folder != null) {
                        val folderName = runCatching {
                            android.provider.DocumentsContract.getTreeDocumentId(android.net.Uri.parse(folder))
                                .substringAfterLast(':').substringAfterLast('/')
                        }.getOrDefault("")
                        Text(if (folderName.isBlank()) "Automatic saving is on" else "Automatic saving to $folderName")
                    }
                    OutlinedButton(onClick = { picker.launch(null) }) {
                        Text(if (folder == null) "Choose auto-save folder" else "Change folder")
                    }
                    if (folder != null) TextButton(onClick = {
                        folder = null
                        prefs.edit().remove("auto_folder").apply()
                    }) { Text("Turn off automatic saving") }
                }

                if (paired) AirBridgeCard {
                    SectionHeading("Text clipboard", "LOCAL WI-FI ONLY")
                    PreferenceRow("Receive clipboard from PC", "Allow Windows text to update this phone's clipboard.", clipboardReceive, onClipboardReceive)
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.65f))
                    PreferenceRow("Auto-send clipboard text", "Checks for changed text when AirBridge is open and in front.", clipboardAutoSend, onClipboardAutoSend)
                    Text("Android cannot read clipboard contents while another app is in front. Return to AirBridge after copying to send automatically.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (!clipboardAutoSend) OutlinedButton(onClick = onManualClipboardSend, enabled = backgroundEnabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Send current clipboard") }
                }



            }
            Text("Private by design · No cloud account or hosted server", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
        }
    }

    if (incomingTransferPending) AlertDialog(
        onDismissRequest = onDeclineIncoming,
        title = { Text("Receive file from Windows?") },
        text = { Text("$incomingTransferName · Choose a save location to accept this transfer.") },
        confirmButton = { TextButton(onClick = onAcceptIncoming) { Text("Choose save location") } },
        dismissButton = { TextButton(onClick = onDeclineIncoming) { Text("Decline") } }
    )
}

@Composable
private fun NavigationSymbol(tab: String) {
    val color = androidx.compose.material3.LocalContentColor.current
    Canvas(Modifier.size(22.dp)) {
        val width = size.width
        val height = size.height
        val stroke = 1.8.dp.toPx()
        fun point(x: Float, y: Float) = androidx.compose.ui.geometry.Offset(x * width, y * height)
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) =
            drawLine(color, point(x1, y1), point(x2, y2), strokeWidth = stroke, cap = StrokeCap.Round)
        when (tab) {
            "Home" -> {
                line(.15f, .47f, .5f, .16f); line(.5f, .16f, .85f, .47f)
                line(.25f, .4f, .25f, .84f); line(.75f, .4f, .75f, .84f)
                line(.25f, .84f, .75f, .84f); line(.45f, .84f, .45f, .62f)
                line(.45f, .62f, .57f, .62f); line(.57f, .62f, .57f, .84f)
            }
            "Transfers" -> {
                line(.18f, .34f, .78f, .34f); line(.63f, .2f, .78f, .34f); line(.63f, .48f, .78f, .34f)
                line(.82f, .67f, .22f, .67f); line(.37f, .53f, .22f, .67f); line(.37f, .81f, .22f, .67f)
            }
            "Pairing" -> {
                drawRoundRect(color, topLeft = point(.25f, .1f), size = androidx.compose.ui.geometry.Size(width * .5f, height * .8f), cornerRadius = androidx.compose.ui.geometry.CornerRadius(width * .08f), style = Stroke(stroke))
                line(.42f, .2f, .58f, .2f); drawCircle(color, radius = stroke * .65f, center = point(.5f, .8f))
            }
            else -> {
                drawCircle(color, radius = width * .27f, center = point(.5f, .5f), style = Stroke(stroke))
                drawCircle(color, radius = width * .08f, center = point(.5f, .5f), style = Stroke(stroke))
                line(.5f, .1f, .5f, .22f); line(.5f, .78f, .5f, .9f)
                line(.1f, .5f, .22f, .5f); line(.78f, .5f, .9f, .5f)
            }
        }
    }
}
@Composable
private fun AirBridgeCard(content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) { Column(Modifier.animateContentSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content) }
}

@Composable
private fun SectionHeading(title: String, eyebrow: String) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(eyebrow, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, letterSpacing = 0.8.sp)
    }
}

@Composable
private fun SignalPill(title: String, value: String, accent: Color, modifier: Modifier = Modifier) {
    Surface(modifier, shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title.uppercase(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, letterSpacing = 0.6.sp)
            Text(value, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = accent)
        }
    }
}

@Composable
private fun PreferenceRow(title: String, description: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit, enabled: Boolean = true) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}

@Composable
private fun StatusNote(text: String) {
    Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
        Text(text, modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun AirBridgeMark(modifier: Modifier = Modifier) {
    val color = MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        val stroke = Stroke(width = size.minDimension * 0.09f, cap = StrokeCap.Round)
        val upper = Path().apply {
            moveTo(size.width * 0.23f, size.height * 0.53f)
            cubicTo(size.width * 0.29f, size.height * 0.12f, size.width * 0.71f, size.height * 0.12f, size.width * 0.77f, size.height * 0.53f)
        }
        val lower = Path().apply {
            moveTo(size.width * 0.36f, size.height * 0.72f)
            cubicTo(size.width * 0.45f, size.height * 0.88f, size.width * 0.55f, size.height * 0.88f, size.width * 0.64f, size.height * 0.72f)
        }
        drawPath(upper, color, style = stroke)
        drawPath(lower, color, style = stroke)
        drawCircle(color, radius = size.minDimension * 0.1f, center = androidx.compose.ui.geometry.Offset(size.width * 0.2f, size.height * 0.63f))
        drawCircle(color, radius = size.minDimension * 0.1f, center = androidx.compose.ui.geometry.Offset(size.width * 0.8f, size.height * 0.63f))
    }
}

@Composable
private fun AuroraButton(onClick:()->Unit, enabled:Boolean, modifier:Modifier, content:@Composable RowScope.()->Unit) {
    val interaction=remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val down by interaction.collectIsPressedAsState()
    val scale=androidx.compose.animation.core.animateFloatAsState(if(down) .97f else 1f,label="Press")
    val gradient=Brush.horizontalGradient(listOf(Color(0xFF2563EB),Color(0xFF4F46E5),Color(0xFF6366F1)))
    Button(onClick=onClick,enabled=enabled,interactionSource=interaction,
        modifier=modifier.graphicsLayer { scaleX=scale.value; scaleY=scale.value }
            .then(if(enabled) Modifier.background(gradient,CircleShape) else Modifier),
        colors=ButtonDefaults.buttonColors(containerColor=Color.Transparent,contentColor=Color.White),content=content)
}