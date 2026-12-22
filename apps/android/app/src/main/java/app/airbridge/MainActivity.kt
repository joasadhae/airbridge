package app.airbridge

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
                        if (!it && !clipboardAutoSend) TransferMeter.clipboardPreview.value = null
                        getSharedPreferences("airbridge", MODE_PRIVATE).edit().putBoolean("clipboard_receive", it).apply()
                    },
                    clipboardAutoSend = clipboardAutoSend,
                    onClipboardAutoSend = { enabled ->
                        clipboardAutoSend = enabled
                        if (!enabled && !clipboardReceive) TransferMeter.clipboardPreview.value = null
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
    val view = androidx.compose.ui.platform.LocalView.current
    androidx.compose.runtime.SideEffect {
        val activity = view.context as? android.app.Activity
        if (activity != null) {
            val controller = androidx.core.view.WindowCompat.getInsetsController(activity.window, view)
            controller.isAppearanceLightStatusBars = !dark
            controller.isAppearanceLightNavigationBars = !dark
        }
    }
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
    var confirmCancelTransfer by remember { mutableStateOf(false) }
    var pairingMode by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("QR") }
    var transferFilter by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("All") }
    var transferMenuExpanded by remember { mutableStateOf(false) }
    val connected = TransferMeter.connected.value
    val pairingError = connectionStatus.contains("rejected", true)
    val discoveryError = connectionStatus.contains("discovery failed", true)
    val reconnecting = connectionStatus.startsWith("Retry:", true) || connectionStatus.contains("connection lost", true)
    val connectionLabel = when {
        connected -> "Connected"
        pairingError || discoveryError -> "Attention needed"
        !backgroundEnabled -> "Stopped"
        reconnecting -> "Reconnecting…"
        else -> "Waiting for Windows"
    }
    val connectionColor = when {
        connected -> if (androidx.compose.foundation.isSystemInDarkTheme()) Color(0xFF34D399) else Color(0xFF15803D)
        pairingError || discoveryError -> MaterialTheme.colorScheme.error
        backgroundEnabled && reconnecting -> if (androidx.compose.foundation.isSystemInDarkTheme()) Color(0xFFFBBF24) else Color(0xFFB45309)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    var page by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("Home") }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                listOf("Home", "Transfers", "Pairing", "Settings").forEach { tab ->
                    NavigationBarItem(selected = page == tab, onClick = { page = tab },
                        icon = {
                            val transferCount = TransferMeter.queueItems.value.size + if (TransferMeter.live.value != null) 1 else 0
                            BadgedBox(badge = {
                                if (tab == "Transfers" && transferCount > 0) Badge(containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary) {
                                    Text(if (transferCount > 99) "99+" else transferCount.toString())
                                }
                            }) { NavigationSymbol(tab) }
                        },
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
                title = {
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        AirBridgeMark(Modifier.size(32.dp))
                        Column {
                            Text("AirBridge", fontWeight = FontWeight.SemiBold, fontSize = 20.sp)
                            Text(if (connected) "Windows PC · Connected" else "Local Wi-Fi companion", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                },
                actions = {
                    Box {
                        IconButton(onClick = { menuExpanded = true }, modifier = Modifier.semantics { contentDescription = "More options" }) { Text("⋮", fontSize = 24.sp) }
                        DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                            DropdownMenuItem(text = { Text("Forget Windows") }, onClick = { menuExpanded = false; onForget() }, enabled = paired)
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface)
            )
        }
    ) { insets ->
        val scroll = rememberScrollState()
        LaunchedEffect(page) { scroll.scrollTo(0) }
        val base = MaterialTheme.colorScheme.background
        Column(
            Modifier.fillMaxSize().background(base).padding(insets).verticalScroll(scroll).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (page == "Pairing" || page == "Home") {
            if (!paired && page == "Home") {
                AirBridgeCard {
                    Text("Connect to your Windows PC", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text("Pair your devices to share files and clipboard text.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    AuroraButton(onClick = { page = "Pairing" }, enabled = true, modifier = Modifier.fillMaxWidth()) { Text("Set up pairing") }
                }
            } else if (page == "Pairing") {
                AirBridgeCard {
                    Text("Connect to your Windows PC", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(if (paired) "Scan a new code to replace the currently paired Windows PC." else "Keep both devices on the same Wi-Fi. Scan the one-time QR code or use a temporary manual code from Windows.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        FilterChip(selected = pairingMode == "QR", onClick = { pairingMode = "QR" }, label = { Text("Scan QR") }, modifier = Modifier.weight(1f), colors = FilterChipDefaults.filterChipColors(selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = .18f), selectedLabelColor = MaterialTheme.colorScheme.primary))
                        FilterChip(selected = pairingMode == "Code", onClick = { pairingMode = "Code" }, label = { Text("8-digit code") }, modifier = Modifier.weight(1f), colors = FilterChipDefaults.filterChipColors(selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = .18f), selectedLabelColor = MaterialTheme.colorScheme.primary))
                    }
                    if (pairingMode == "QR") {
                        Surface(
                            modifier = Modifier.align(androidx.compose.ui.Alignment.CenterHorizontally).size(150.dp),
                            shape = RoundedCornerShape(18.dp),
                            border = androidx.compose.foundation.BorderStroke(2.dp, MaterialTheme.colorScheme.primary.copy(alpha = .6f)),
                            color = MaterialTheme.colorScheme.background
                        ) {
                            Box(contentAlignment = androidx.compose.ui.Alignment.Center, modifier = Modifier.padding(16.dp)) {
                                Text("Open the Windows QR code, then tap Scan", color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center, style = MaterialTheme.typography.bodySmall)
                            }
                        }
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
                            Box(contentAlignment = androidx.compose.ui.Alignment.Center) {
                                val iconColor = MaterialTheme.colorScheme.primary
                                Canvas(Modifier.size(23.dp)) {
                                    val stroke = 1.8.dp.toPx()
                                    drawRoundRect(color = iconColor, topLeft = androidx.compose.ui.geometry.Offset(size.width * .12f, size.height * .14f), size = androidx.compose.ui.geometry.Size(size.width * .76f, size.height * .56f), cornerRadius = androidx.compose.ui.geometry.CornerRadius(2.dp.toPx()), style = Stroke(width = stroke))
                                    drawLine(iconColor, androidx.compose.ui.geometry.Offset(size.width * .5f, size.height * .7f), androidx.compose.ui.geometry.Offset(size.width * .5f, size.height * .86f), strokeWidth = stroke, cap = StrokeCap.Round)
                                    drawLine(iconColor, androidx.compose.ui.geometry.Offset(size.width * .32f, size.height * .86f), androidx.compose.ui.geometry.Offset(size.width * .68f, size.height * .86f), strokeWidth = stroke, cap = StrokeCap.Round)
                                }
                            }
                        }
                        Column(Modifier.weight(1f)) {
                            Text("Windows PC", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(if (connected) "Paired · Connected" else "Pairing saved · Waiting for connection", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        Surface(shape = RoundedCornerShape(50), color = connectionColor.copy(alpha = .12f),
                            border = androidx.compose.foundation.BorderStroke(1.dp, connectionColor.copy(alpha = .45f))) {
                            Text("●  $connectionLabel", modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                color = connectionColor, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                        }
                        Text("BLE not monitored", color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall)
                    }
                    if (!connected) Text(connectionStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    AuroraButton(onClick = onSendFile, enabled = backgroundEnabled,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Canvas(Modifier.size(20.dp)) {
                                val w = 2.dp.toPx()
                                drawLine(Color.White, androidx.compose.ui.geometry.Offset(size.width * .5f, size.height * .62f), androidx.compose.ui.geometry.Offset(size.width * .5f, size.height * .12f), w, cap = StrokeCap.Round)
                                drawLine(Color.White, androidx.compose.ui.geometry.Offset(size.width * .3f, size.height * .32f), androidx.compose.ui.geometry.Offset(size.width * .5f, size.height * .12f), w, cap = StrokeCap.Round)
                                drawLine(Color.White, androidx.compose.ui.geometry.Offset(size.width * .7f, size.height * .32f), androidx.compose.ui.geometry.Offset(size.width * .5f, size.height * .12f), w, cap = StrokeCap.Round)
                                val tray = Path().apply { moveTo(size.width * .15f, size.height * .62f); lineTo(size.width * .15f, size.height * .86f); lineTo(size.width * .85f, size.height * .86f); lineTo(size.width * .85f, size.height * .62f) }
                                drawPath(tray, Color.White, style = Stroke(width = w, cap = StrokeCap.Round))
                            }
                            Spacer(Modifier.width(8.dp))
                            Text("Send files")
                        }
                }
                AirBridgeCard {
                    PreferenceRow("Clipboard sync", "Send copied text when AirBridge is open.", clipboardAutoSend, onClipboardAutoSend)
                    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Latest clipboard text", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(TransferMeter.clipboardPreview.value?.takeIf { it.isNotBlank() } ?: "No clipboard text yet", style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        }
                    }
                    Text("Android checks clipboard text while AirBridge is in front.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (!clipboardAutoSend) OutlinedButton(onClick = onManualClipboardSend, enabled = backgroundEnabled, modifier = Modifier.fillMaxWidth()) { Text("Send current clipboard") }
                }
                TransferMeter.live.value?.let { (fraction, label) ->
                    AirBridgeCard {
                        Text("Active transfer", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(label, style = MaterialTheme.typography.bodySmall)
                        AuroraProgress(fraction)
                        TextButton(onClick = { page = "Transfers" }) { Text("View transfer") }
                    }
                }
            }
            }
            if (!connected && (page == "Home" || page == "Pairing") && (pairingError || discoveryError)) {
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
                        if (pairingError && paired) TextButton(onClick = { onForget(); page = "Pairing" }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onErrorContainer)) { Text("Forget and pair again") }
                    }
                }
            }
            if (page == "Pairing" && paired) {
                AirBridgeCard {
                    Text("Windows PC", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(if (connected) "Paired · Connected" else "Pairing saved · Waiting for connection")
                    Text("Use the menu to forget this computer.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (page == "Transfers" && !paired) {
                Text("Pair with Windows on the Pairing page to send files.")
            }
            if (page == "Transfers" && paired) {
                val ctx = androidx.compose.ui.platform.LocalContext.current
                val prefs = remember { ctx.getSharedPreferences("airbridge",0) }
                val noTransfers = TransferMeter.recent.value.isEmpty() && TransferMeter.queueItems.value.isEmpty() && TransferMeter.live.value == null
                if (noTransfers) {
                    Text("Transfers", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    AirBridgeCard {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 20.dp),
                            horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text("No transfers yet", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text("Send a file or share one from another Android app.", textAlign = androidx.compose.ui.text.style.TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            AuroraButton(onClick = onSendFile, enabled = backgroundEnabled, modifier = Modifier.heightIn(min = 48.dp)) { Text("Send a file") }
                            if (!backgroundEnabled) Text("Turn on background connectivity in Settings to send files.", textAlign = androidx.compose.ui.text.style.TextAlign.Center, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Text("Transfers", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    IconButton(onClick = onSendFile, enabled = backgroundEnabled, modifier = Modifier.semantics { contentDescription = "Send a file" }) {
                        Text("+", fontSize = 28.sp, color = if (backgroundEnabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Box {
                        IconButton(onClick = { transferMenuExpanded = true }, modifier = Modifier.semantics { contentDescription = "Transfer options" }) {
                            Text("⋮", fontSize = 24.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        DropdownMenu(expanded = transferMenuExpanded, onDismissRequest = { transferMenuExpanded = false }) {
                            listOf("All", "Active", "History").forEach { filter ->
                                DropdownMenuItem(text = { Text((if (transferFilter == filter) "✓  " else "    ") + when (filter) {
                                    "Active" -> "Active and queued"
                                    "History" -> "Transfer history"
                                    else -> "All transfers"
                                }) }, onClick = { transferFilter = filter; transferMenuExpanded = false })
                            }
                            if (TransferMeter.queueItems.value.isNotEmpty()) {
                                HorizontalDivider()
                                DropdownMenuItem(text = { Text(if (TransferMeter.queuePaused.value) "Resume queue" else "Pause queue") }, enabled = backgroundEnabled, onClick = {
                                    transferMenuExpanded = false
                                    ctx.startService(Intent(ctx, AirBridgeService::class.java).setAction(AirBridgeService.ACTION_PAUSE_QUEUE))
                                })
                                DropdownMenuItem(text = { Text("Clear waiting files") }, enabled = backgroundEnabled, onClick = {
                                    transferMenuExpanded = false
                                    ctx.startService(Intent(ctx, AirBridgeService::class.java).setAction(AirBridgeService.ACTION_CLEAR_QUEUE))
                                })
                            }
                        }
                    }
                }
                if (!backgroundEnabled) Text("Turn on background connectivity in Settings to send files.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (transferFilter != "All") Text(if (transferFilter == "Active") "Active and queued" else "Transfer history", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (transferFilter == "Active" && TransferMeter.live.value == null && TransferMeter.queueItems.value.isEmpty()) {
                    AirBridgeCard { Text("No active transfers", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                if (transferFilter != "History") TransferMeter.live.value?.let { (fraction, label) ->
                    val smooth = androidx.compose.animation.core.animateFloatAsState(fraction, androidx.compose.animation.core.tween(210), label = "Transfer progress")
                    AirBridgeCard {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(label.substringBefore(" · "), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                Text(label.substringAfter(" · ", "Transfer in progress"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                            }
                            if (TransferMeter.canPauseSend.value) {
                                val action = if (TransferMeter.sendPaused.value) "Resume transfer" else "Pause transfer"
                                IconButton(onClick = {
                                    ctx.startService(Intent(ctx, AirBridgeService::class.java).setAction(AirBridgeService.ACTION_PAUSE_SEND))
                                }, modifier = Modifier.semantics { contentDescription = action }) {
                                    QueueActionIcon(if (TransferMeter.sendPaused.value) "play" else "pause")
                                }
                            }
                            IconButton(onClick = { confirmCancelTransfer = true },
                                modifier = Modifier.semantics { contentDescription = "Cancel transfer and clear queue" }) {
                                QueueActionIcon("clear", MaterialTheme.colorScheme.error)
                            }
                        }
                        AuroraProgress(smooth.value)
                    }                }
                    if (transferFilter != "History" && TransferMeter.queueItems.value.isNotEmpty()) {
                    val waiting = TransferMeter.queueItems.value
                    waiting.forEach { item ->
                        AirBridgeCard {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(item.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                    Text(if (TransferMeter.queuePaused.value) "Queue paused" else "Queued", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                IconButton(enabled = backgroundEnabled, onClick = {
                                    ctx.startService(Intent(ctx, AirBridgeService::class.java).setAction(AirBridgeService.ACTION_REMOVE_QUEUED).putExtra(AirBridgeService.EXTRA_QUEUE_ID, item.id))
                                }, modifier = Modifier.semantics { contentDescription = "Remove ${item.name} from queue" }) {
                                    QueueActionIcon("clear", MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                    }
                    if (transferFilter != "Active") {
                    if(TransferMeter.recent.value.isEmpty() && transferFilter == "History") AirBridgeCard { Text("No recent transfers", color = MaterialTheme.colorScheme.onSurfaceVariant) }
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
                                val parts = label.split(" · ", limit = 4)
                                val fileName = if (row != null && parts.size >= 3) parts[2] else parts.getOrElse(1) { parts[0] }
                                val details = if (row != null && parts.size >= 3)
                                    listOfNotNull(parts.getOrNull(0), parts.getOrNull(1), parts.getOrNull(3)).joinToString(" · ")
                                else if (parts.size > 1) parts[0] else ""
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(fileName, style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                                    if (details.isNotBlank()) Text(details, style = MaterialTheme.typography.bodySmall,
                                        color = if (transferError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (row != null && row.optString("uri").isNotBlank()) {
                                    val uri = android.net.Uri.parse(row.optString("uri"))
                                    if (row.optBoolean("outgoing")) {
                                        TextButton(onClick = { onRetry(uri) }, enabled = backgroundEnabled, colors = ButtonDefaults.textButtonColors(contentColor = if (transferError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)) { Text(if (transferError) "Retry" else "Send again") }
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
                    if (status.contains("File", ignoreCase = true) || status.contains("transfer", ignoreCase = true)) StatusNote(status)
                }
            }
            if (page == "Settings") {
                val settingsContext = androidx.compose.ui.platform.LocalContext.current
                val settingsPreferences = remember { settingsContext.getSharedPreferences("airbridge", android.content.Context.MODE_PRIVATE) }
                var startAfterReboot by remember { mutableStateOf(settingsPreferences.getBoolean("start_after_reboot", true)) }
                AirBridgeCard(attention = true) {
                    Text("Battery optimization guidance", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = if (androidx.compose.foundation.isSystemInDarkTheme()) Color(0xFFFBBF24) else Color(0xFF92400E))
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
                            ctx.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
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
        }
    }

    if (confirmCancelTransfer) {
        val context = androidx.compose.ui.platform.LocalContext.current
        AlertDialog(
            onDismissRequest = { confirmCancelTransfer = false },
            title = { Text("Cancel transfer?") },
            text = { Text("This will cancel the current transfer and clear waiting files from the queue.") },
            confirmButton = { TextButton(onClick = {
                confirmCancelTransfer = false
                context.startService(Intent(context, AirBridgeService::class.java).setAction(AirBridgeService.ACTION_CANCEL_TRANSFER))
            }) { Text("Cancel transfer") } },
            dismissButton = { TextButton(onClick = { confirmCancelTransfer = false }) { Text("Keep transferring") } }
        )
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
private fun QueueActionIcon(action: String, color: Color = androidx.compose.material3.LocalContentColor.current) {
    Canvas(Modifier.size(20.dp)) {
        val stroke = 1.8.dp.toPx()
        fun p(x: Float, y: Float) = androidx.compose.ui.geometry.Offset(x * size.width, y * size.height)
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) =
            drawLine(color, p(x1, y1), p(x2, y2), strokeWidth = stroke, cap = StrokeCap.Round)
        when (action) {
            "pause" -> { line(.35f, .2f, .35f, .8f); line(.65f, .2f, .65f, .8f) }
            "play" -> { line(.3f, .2f, .75f, .5f); line(.75f, .5f, .3f, .8f); line(.3f, .8f, .3f, .2f) }
            else -> {
                line(.2f, .25f, .8f, .25f); line(.4f, .15f, .6f, .15f)
                line(.3f, .25f, .35f, .85f); line(.7f, .25f, .65f, .85f)
                line(.35f, .85f, .65f, .85f); line(.45f, .4f, .45f, .7f); line(.55f, .4f, .55f, .7f)
            }
        }
    }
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
                line(.34f, .82f, .34f, .18f); line(.2f, .33f, .34f, .18f); line(.48f, .33f, .34f, .18f)
                line(.66f, .18f, .66f, .82f); line(.52f, .67f, .66f, .82f); line(.8f, .67f, .66f, .82f)
            }
            "Pairing" -> {
                fun corner(x: Float, y: Float) {
                    drawRoundRect(color, topLeft = point(x, y), size = androidx.compose.ui.geometry.Size(width * .25f, height * .25f), cornerRadius = androidx.compose.ui.geometry.CornerRadius(width * .025f), style = Stroke(stroke))
                }
                corner(.13f, .13f); corner(.62f, .13f); corner(.13f, .62f)
                line(.62f, .62f, .62f, .85f); line(.62f, .85f, .85f, .85f); line(.8f, .62f, .86f, .62f); line(.86f, .62f, .86f, .7f)
            }
            else -> {
                val gear = Path().apply {
                    for (i in 0 until 32) {
                        val angle = 2.0 * Math.PI * i / 32.0
                        val radius = if (i % 4 == 1 || i % 4 == 2) .42f else .33f
                        val x = width * (.5f + radius * kotlin.math.cos(angle).toFloat())
                        val y = height * (.5f + radius * kotlin.math.sin(angle).toFloat())
                        if (i == 0) moveTo(x, y) else lineTo(x, y)
                    }
                    close()
                }
                drawPath(gear, color, style = Stroke(stroke, join = androidx.compose.ui.graphics.StrokeJoin.Round))
                drawCircle(color, radius = width * .12f, center = point(.5f, .5f), style = Stroke(stroke))
            }
        }
    }
}
@Composable
private fun AirBridgeCard(attention: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, if (attention) Color(0xFF92620C) else MaterialTheme.colorScheme.outline),
        colors = CardDefaults.cardColors(containerColor = if (!attention) MaterialTheme.colorScheme.surface else if (androidx.compose.foundation.isSystemInDarkTheme()) Color(0xFF241C0F) else Color(0xFFFFF7E6))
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
    Box(modifier.background(Brush.linearGradient(listOf(Color(0xFF1E293B), Color(0xFF0F172A))), RoundedCornerShape(10.dp)),
        contentAlignment = androidx.compose.ui.Alignment.Center) {
        androidx.compose.foundation.Image(
            painter = androidx.compose.ui.res.painterResource(R.drawable.ic_launcher_foreground),
            contentDescription = null,
            modifier = Modifier.fillMaxSize()
        )
    }
}
@Composable
private fun AuroraProgress(value: Float) {
    val fraction = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f
    Box(
        Modifier.fillMaxWidth().height(6.dp)
            .progressSemantics(fraction)
            .background(MaterialTheme.colorScheme.surfaceVariant, CircleShape)
    ) {
        Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(
            Brush.horizontalGradient(listOf(Color(0xFF3B82F6), Color(0xFF6366F1), Color(0xFF10B981))), CircleShape))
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
