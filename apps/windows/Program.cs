global using System.IO;
using System.Buffers.Binary;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using System.Security.Cryptography;
using System.Collections.Concurrent;
using System.Runtime.InteropServices;
using System.Windows.Forms;
using Microsoft.Win32;
using Windows.Devices.Bluetooth.Advertisement;
using Windows.Networking;
using Windows.Networking.Sockets;
using Windows.Networking.ServiceDiscovery.Dnssd;
using Windows.Storage.Streams;

namespace AirBridge.Windows;

internal static class Program
{
    private static readonly Guid ServiceUuid = Guid.Parse("3bb1b27c-9b4a-4fe1-a578-2e1bb9f82110");
    private const int LegacyChunkSize = 32 * 1024;
    private const int TransferChunkSize = 128 * 1024;
    private const int MaxFrameBytes = 512 * 1024;

    private static int ChunkSize(JsonElement message) =>
        message.TryGetProperty("maxChunkBytes", out var limit) && limit.TryGetInt32(out var size)
            ? Math.Clamp(size, LegacyChunkSize, TransferChunkSize)
            : LegacyChunkSize;
    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attribute, ref int value, int size);

    [DllImport("user32.dll")]
    private static extern bool ReleaseCapture();
    [DllImport("user32.dll")]
    private static extern IntPtr SendMessage(IntPtr hwnd, int message, IntPtr wParam, IntPtr lParam);

    private static bool FindHeaderButton(System.Windows.DependencyObject source)
    {
        while (source is not null)
        {
            if (source is System.Windows.Controls.Primitives.ButtonBase) return true;
            source = System.Windows.Media.VisualTreeHelper.GetParent(source);
        }
        return false;
    }

    private sealed class AirBridgeWindow : Form
    {
        public void SetMaximizedWorkArea() => MaximizedBounds = Screen.FromHandle(Handle).WorkingArea with { Location = Point.Empty };
        protected override void WndProc(ref Message message)
        {
            const int wmNcHitTest = 0x84;
            if (message.Msg == wmNcHitTest && WindowState == FormWindowState.Normal)
            {
                var packed = message.LParam.ToInt64();
                var point = PointToClient(new Point(unchecked((short)(packed & 0xffff)), unchecked((short)((packed >> 16) & 0xffff))));
                var edge = Math.Max(6, DeviceDpi * 8 / 96);
                bool left = point.X < edge, right = point.X >= ClientSize.Width - edge;
                bool top = point.Y < edge, bottom = point.Y >= ClientSize.Height - edge;
                int hit = top ? (left ? 13 : right ? 14 : 12) : bottom ? (left ? 16 : right ? 17 : 15) : left ? 10 : right ? 11 : 0;
                if (hit != 0) { message.Result = (IntPtr)hit; return; }
            }
            base.WndProc(ref message);
        }
    }

    private static Form? window;
    private static string status="Starting local discovery…", pairingStatus="", pairingInstructions="", wifiStatus="Waiting", bleStatus="Searching";
    private static BluetoothLEAdvertisementWatcher? watcher;
    private static BluetoothLEAdvertisementPublisher? publisher;
    private static StreamSocketListener? listener;
    private static StreamSocket? activePeer;
    private static bool authenticatedPeer;
    private static readonly object peerGate = new();
    private static TaskCompletionSource? activePeerFinished;
    private static Action? refreshUi;

    private static DnssdServiceInstance? service;
    private static NotifyIcon? tray;
    private static readonly List<TransferToastForm> transferToasts = [];
    private static TransferToastForm? incomingOfferToast;
    private static int unreadTransferCount;

    private static int meter;
    private static string speed="", historyFile="";
    private sealed record Entry(string Label, string? Path=null, bool Outgoing=false)
    {
        [System.Text.Json.Serialization.JsonIgnore]
        public string FileName => Path is null ? Label : System.IO.Path.GetFileName(Path);
        [System.Text.Json.Serialization.JsonIgnore]
        public string Details => Path is null ? "" : Label.Replace($" · {FileName} · ", " · ", StringComparison.Ordinal);
        [System.Text.Json.Serialization.JsonIgnore]
        public string FileType => Path is null ? "" : (System.IO.Path.GetExtension(Path).TrimStart('.').ToUpperInvariant() is { Length: > 0 } extension ? extension[..Math.Min(extension.Length, 3)] : "FILE");
        [System.Text.Json.Serialization.JsonIgnore]
        public string StateLabel => HasError ? "Failed" : Label.Contains("canceled", StringComparison.OrdinalIgnoreCase) ? "Canceled" : "Completed";
        public bool HasError => Label.Contains("interrupted", StringComparison.OrdinalIgnoreCase)
            || Label.Contains("failed", StringComparison.OrdinalIgnoreCase)
            || Label.Contains("declined", StringComparison.OrdinalIgnoreCase);
    }
    private sealed record QueueEntry(string FullPath, string State)
    {
        public string FileName => Path.GetFileName(FullPath);
        public string FileType => Path.GetExtension(FileName).TrimStart('.').ToUpperInvariant() is { Length: > 0 } extension ? extension[..Math.Min(extension.Length, 3)] : "FILE";
    }
    private static readonly List<Entry> recent=new();
    private static void SaveHistory(){
        try { File.WriteAllText(historyFile,JsonSerializer.Serialize(recent)); }
        catch(Exception e) when(e is IOException or UnauthorizedAccessException){ SetStatus("Could not save transfer history."); }
        refreshUi?.Invoke();
    }
    private static void Record(string label,string path,bool outgoing){
        recent.Insert(0,new Entry($"{DateTime.Now:g} · {label}",path,outgoing));
        if(recent.Count>10)recent.RemoveRange(10,recent.Count-10);
        SaveHistory();
    }
    private static (double Scale, string Label) SizeUnit(long bytes) => bytes switch
    {
        >= 1_000_000_000 => (1_000_000_000, "GB"),
        >= 1_000_000 => (1_000_000, "MB"),
        >= 1_000 => (1_000, "KB"),
        _ => (1, "B")
    };

    private static string FormatSize(long bytes)
    {
        var unit = SizeUnit(bytes);
        return $"{bytes / unit.Scale:#,0.##} {unit.Label}";
    }

    private static string FormatProgress(long done, long total)
    {
        var unit = SizeUnit(total);
        return $"{done / unit.Scale:#,0.##} / {total / unit.Scale:#,0.##} {unit.Label}";
    }

    private static void Progress(string name, long done, long total, long start, long offset = 0)
    {
        if (total <= 0 || done <= offset) return;
        double rate = (done-offset) * 1000d / Math.Max(1, Environment.TickCount64 - start);
        window?.BeginInvoke(() => {
            meter = (int)Math.Clamp(done * 100 / total, 0, 100);
            speed = $"{meter}% · {FormatProgress(done, total)} · {rate/1e6:F2} MB/s · ~{(total-done)/rate:F0} s left · {name}";
        });
    }
    private static volatile bool transferActive;
    private static volatile bool canPauseSend;
    private static volatile bool sendPaused;
    private static volatile bool cancelRequested;
    private static volatile bool autoReceive;
    private static volatile bool nearby;
    private static bool exitRequested;
    private static readonly object pairingGate = new();
    private static byte[] pairingSecret = [];
    private static byte[]? qrSecret;
    private static byte[]? manualSecret;
    private static long enrollmentDeadline;
    private static readonly SemaphoreSlim pairingSlots = new(8);
    private static int pairingGeneration;
    private static int failedPairingAttempts;
    private static volatile bool clipboardSync;
    private static volatile bool clipboardReceive;
    private static System.Drawing.Icon? trayIcon;
    private static readonly ConcurrentQueue<string> outgoingClipboard = new();
    private static readonly ConcurrentQueue<string> outgoingFiles = new();
    private static readonly object queueGate = new();
    private static bool queuePaused;
    private sealed record RetryOffer(string File, string? ResumeId, int Attempts, long ReadyAt);
    private static RetryOffer? retryOffer;
    private sealed class ResumeDisconnectedException(string id, Exception cause) : IOException("Transfer interrupted", cause)
    {
        public string TransferId { get; } = id;
    }
    private sealed class OfferDisconnectedException : IOException;

    private static void ClearSendQueue()
    {
        lock (queueGate)
        {
            retryOffer = null;
            outgoingFiles.Clear();
        }
    }

    private static bool RemoveQueuedFile(string path)
    {
        lock (queueGate)
        {
            if (retryOffer is { } retry && string.Equals(retry.File, path, StringComparison.OrdinalIgnoreCase))
            {
                retryOffer = null;
                return true;
            }
            var removed = false;
            var remaining = new List<string>();
            while (outgoingFiles.TryDequeue(out var queued))
            {
                if (!removed && string.Equals(queued, path, StringComparison.OrdinalIgnoreCase)) removed = true;
                else remaining.Add(queued);
            }
            foreach (var queued in remaining) outgoingFiles.Enqueue(queued);
            return removed;
        }
    }

    private static bool TryTakeFile(out string filePath, out bool isRetry, out string? resumeId, out int attempts)
    {
        lock (queueGate)
        {
            isRetry = false;
            resumeId = null;
            attempts = 0;
            if (!queuePaused && retryOffer is { } retry)
            {
                if (Environment.TickCount64 < retry.ReadyAt)
                {
                    filePath = "";
                    return false;
                }
                retryOffer = null;
                attempts = retry.Attempts;
                filePath = retry.File;
                resumeId = retry.ResumeId;
                isRetry = true;
                return true;
            }
            if (!queuePaused && outgoingFiles.TryDequeue(out var path))
            {
                filePath = path;
                return true;
            }
        }
        filePath = "";
        return false;
    }
    private static string? lastClipboardText;
    private static string receiveFolder = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Downloads", "AirBridge");

    [STAThread]
    private static void Main(string[] args)
    {
        var inbox = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),"AirBridge","offers");
        Directory.CreateDirectory(inbox);
        using var instance = new Mutex(true, @"Local\AirBridge.Desktop", out var first);
        if (args.FirstOrDefault()=="--send")
            foreach(var path in args.Skip(1).Where(File.Exists))
                File.WriteAllText(Path.Combine(inbox,Guid.NewGuid()+".offer"),Path.GetFullPath(path));
        if (!first) return;
        const string settingsKey = @"HKEY_CURRENT_USER\Software\AirBridge";
        var launchOnStartup = Microsoft.Win32.Registry.GetValue(settingsKey, "LaunchOnStartup", 1) is not 0;
        var startMinimized = Microsoft.Win32.Registry.GetValue(settingsKey, "StartMinimized", 1) is not 0;
        var minimizeOnClose = Microsoft.Win32.Registry.GetValue(settingsKey, "MinimizeOnClose", 1) is not 0;
        ConfigureStartup(launchOnStartup, startMinimized);
        Directory.CreateDirectory(receiveFolder);
        pairingSecret = PairingStore.LoadPairedKey() ?? [];
        ApplicationConfiguration.Initialize();

        UpdatePairingStatus();
        window = new AirBridgeWindow { FormBorderStyle = FormBorderStyle.None, Text = "AirBridge", Width = 900, Height = 680, MinimumSize = new Size(780, 600), StartPosition = FormStartPosition.CenterScreen, BackColor = Color.FromArgb(7,9,15), Font = new Font("Segoe UI", 9f) };
        window.HandleCreated += (_, _) =>
        {
            var light = Microsoft.Win32.Registry.GetValue(
                @"HKEY_CURRENT_USER\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize",
                "AppsUseLightTheme", 0) is int value && value != 0;
            var dark = light ? 0 : 1;
            _ = DwmSetWindowAttribute(window.Handle, 20, ref dark, sizeof(int));
        };
        void QueuePaths(string[] paths) {
            lock (queueGate) foreach(var path in paths.Where(File.Exists)) outgoingFiles.Enqueue(path);
            SetStatus("Files queued for Android");
        }
        window.AllowDrop=true;
        window.DragEnter += (_,e)=>e.Effect=e.Data?.GetDataPresent(DataFormats.FileDrop)==true ? DragDropEffects.Copy : DragDropEffects.None;
        window.DragDrop += (_,e)=>{if(e.Data?.GetData(DataFormats.FileDrop) is string[] paths) QueuePaths(paths);};
        using var poll = new System.Windows.Forms.Timer { Interval=750 };
        poll.Tick += (_,_)=>{
            try {
                foreach(var file in Directory.EnumerateFiles(inbox,"*.offer")){
                    var path=File.ReadAllText(file);
                    File.Delete(file);
                    QueuePaths([path]);
                }
            } catch(IOException) {}
        };
        poll.Start();
        Microsoft.Win32.Registry.SetValue(@"HKEY_CURRENT_USER\Software\Classes\*\shell\Send to AirBridge\command","", $"\"{Application.ExecutablePath}\" --send \"%1\"");
        var historyPath=Path.Combine(inbox,"history.json");
        try { if(File.Exists(historyPath)) recent.AddRange(JsonSerializer.Deserialize<JsonElement[]>(File.ReadAllText(historyPath))!.Take(10).Select(x=>x.ValueKind==JsonValueKind.String ? new Entry(x.GetString()!) : x.Deserialize<Entry>()!)); } catch(Exception ex) when(ex is IOException or JsonException) {}
        historyFile=historyPath;
        void ChooseFile()
        {
            using var dialog = new System.Windows.Forms.OpenFileDialog { Title = "Choose files to send", CheckFileExists = true, Multiselect = true };
            if (dialog.ShowDialog(window) != DialogResult.OK) return;
            lock (queueGate) foreach (var file in dialog.FileNames) outgoingFiles.Enqueue(file);
            SetStatus($"Queued {dialog.FileNames.Length} file(s) for Android.");
        }
        var view = new Dashboard();
        view.PreviewMouseLeftButtonDown += (_, e) =>
        {
            if (window!.WindowState != FormWindowState.Normal) return;
            var point = e.GetPosition(view);
            const double edge = 5;
            bool left = point.X < edge, right = point.X >= view.ActualWidth - edge;
            bool top = point.Y < edge, bottom = point.Y >= view.ActualHeight - edge;
            int hit = top ? (left ? 13 : right ? 14 : 12) : bottom ? (left ? 16 : right ? 17 : 15) : left ? 10 : right ? 11 : 0;
            if (hit == 0) return;
            e.Handled = true;
            ReleaseCapture();
            SendMessage(window.Handle, 0x00A1, (IntPtr)hit, IntPtr.Zero);
        };
        view.MinimizeWindow.Click += (_, _) => window.WindowState = FormWindowState.Minimized;
        void ToggleMaximize()
        {
            if (window!.WindowState == FormWindowState.Maximized) window.WindowState = FormWindowState.Normal;
            else { ((AirBridgeWindow)window).SetMaximizedWorkArea(); window.WindowState = FormWindowState.Maximized; }
        }
        view.MaximizeWindow.Click += (_, _) => ToggleMaximize();
        view.CloseWindow.Click += (_, _) => window.Close();
        window.Resize += (_, _) =>
        {
            var maximized = window.WindowState == FormWindowState.Maximized;
            view.MaximizeWindow.Content = maximized ? "\uE923" : "\uE922";
            view.MaximizeWindow.ToolTip = maximized ? "Restore" : "Maximize";
            System.Windows.Automation.AutomationProperties.SetName(view.MaximizeWindow, maximized ? "Restore window" : "Maximize window");
        };
        view.WindowHeader.MouseLeftButtonDown += (_, e) =>
        {
            if (e.OriginalSource is System.Windows.DependencyObject source && FindHeaderButton(source)) return;
            if (e.ClickCount == 2) ToggleMaximize();
            else if (window.WindowState == FormWindowState.Normal) { ReleaseCapture(); SendMessage(window.Handle, 0x00A1, (IntPtr)2, IntPtr.Zero); }
        };
        view.Startup.IsChecked = launchOnStartup;
        view.StartMinimized.IsChecked = startMinimized;
        view.MinimizeOnClose.IsChecked = minimizeOnClose;
        void SaveWindowPreference(string name, bool enabled)
        {
            try { Microsoft.Win32.Registry.SetValue(settingsKey, name, enabled ? 1 : 0); }
            catch (Exception ex) when (ex is UnauthorizedAccessException or IOException or System.Security.SecurityException)
            { SetStatus("Windows preference could not be saved for the next launch."); }
        }
        view.Startup.Click += (_, _) => {
            launchOnStartup = view.Startup.IsChecked == true;
            SaveWindowPreference("LaunchOnStartup", launchOnStartup);
            ConfigureStartup(launchOnStartup, startMinimized);
        };
        view.StartMinimized.Click += (_, _) => {
            startMinimized = view.StartMinimized.IsChecked == true;
            SaveWindowPreference("StartMinimized", startMinimized);
            ConfigureStartup(launchOnStartup, startMinimized);
        };
        view.MinimizeOnClose.Click += (_, _) => {
            minimizeOnClose = view.MinimizeOnClose.IsChecked == true;
            SaveWindowPreference("MinimizeOnClose", minimizeOnClose);
        };
        clipboardSync=Microsoft.Win32.Registry.GetValue(settingsKey,"ClipboardSync",1) is not 0;
        clipboardReceive = Microsoft.Win32.Registry.GetValue(settingsKey, "ClipboardReceive", clipboardSync ? 1 : 0) is not 0;
        var clipboardTimer = new System.Windows.Forms.Timer { Interval = 700 };
        void SaveClipboardPreference()
        {
            clipboardSync=view.Sync.IsChecked==true;
            lastClipboardText = null;
            if (!clipboardSync) outgoingClipboard.Clear();
            try { Microsoft.Win32.Registry.SetValue(settingsKey, "ClipboardSync", clipboardSync ? 1 : 0); }
            catch (Exception ex) when (ex is UnauthorizedAccessException or IOException or System.Security.SecurityException)
            {
                SetStatus("Clipboard preference could not be saved for the next launch.");
            }
        }
        view.Sync.Click += (_, _) => { view.OverviewSync.IsChecked = view.Sync.IsChecked; SaveClipboardPreference(); };
        view.OverviewSync.Click += (_, _) => { view.Sync.IsChecked = view.OverviewSync.IsChecked; SaveClipboardPreference(); };
        clipboardTimer.Tick += (_, _) =>
        {
            try
            {
                if (clipboardSync != true || !Clipboard.ContainsText()) return;
                var text = Clipboard.GetText();
                if (text.Length > 64 * 1024 || text == lastClipboardText) return;
                lastClipboardText = text;
                outgoingClipboard.Enqueue(text);
            }
            catch (ExternalException) { }
        };
        clipboardTimer.Start();

        window.Controls.Add(new System.Windows.Forms.Integration.ElementHost { Dock=DockStyle.Fill, Child=view });
        view.Send.Click+=(_,_)=>ChooseFile();
        view.Choose.Click+=(_,_)=>ChooseFile();
        view.DropChoose.Click+=(_,_)=>ChooseFile();
        view.OpenClipboard.Click+=(_,_)=>view.OpenClipboardPage();
        view.OpenTransfers.Click+=(_,_)=>view.OpenTransfersPage();
        view.OpenPairing.Click+=(_,_)=>view.OpenPairingPage();
        view.PauseSend.Click += (_, _) =>
        {
            if (canPauseSend) sendPaused = !sendPaused;
            refreshUi?.Invoke();
        };
        view.Cancel.Click+=(_,_)=>CancelCurrentTransfer();
        view.Sync.IsChecked=clipboardSync;
        view.OverviewSync.IsChecked=clipboardSync;
        view.ReceiveSync.IsChecked = clipboardReceive;
        view.ReceiveSync.Click += (_, _) =>
        {
            clipboardReceive = view.ReceiveSync.IsChecked == true;
            try { Microsoft.Win32.Registry.SetValue(settingsKey, "ClipboardReceive", clipboardReceive ? 1 : 0); }
            catch (Exception ex) when (ex is UnauthorizedAccessException or IOException or System.Security.SecurityException)
            {
                SetStatus("Clipboard preference could not be saved for the next launch.");
            }
        };

        if (Microsoft.Win32.Registry.GetValue(settingsKey, "ReceiveFolder", null) is string savedFolder && Directory.Exists(savedFolder)) receiveFolder = savedFolder;
        view.Automatic.Click+=(_,_)=>autoReceive=view.Automatic.IsChecked==true;
        view.PathLabel.Text=receiveFolder;
        view.Change.Click+=(_,_)=>{
            using var picker=new FolderBrowserDialog { SelectedPath=receiveFolder };
            if (picker.ShowDialog(window) == DialogResult.OK)
            {
                view.PathLabel.Text = receiveFolder = picker.SelectedPath;
                try { Microsoft.Win32.Registry.SetValue(settingsKey, "ReceiveFolder", receiveFolder); }
                catch (Exception ex) when (ex is UnauthorizedAccessException or IOException or System.Security.SecurityException)
                {
                    SetStatus("Receive folder could not be saved for the next launch.");
                }
            }
        };
        view.Folder.Click+=(_,_)=>{
            if(Directory.Exists(receiveFolder)) System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(receiveFolder){UseShellExecute=true});
        };
        view.DragOver+=(_,e)=>{
            var files = e.Data.GetDataPresent(System.Windows.DataFormats.FileDrop);
            var point = e.GetPosition(view.DropZone);
            view.SetDropHover(files && view.CurrentPage == 0 && point.X >= 0 && point.Y >= 0 &&
                point.X < view.DropZone.ActualWidth && point.Y < view.DropZone.ActualHeight);
            e.Effects=files?System.Windows.DragDropEffects.Copy:System.Windows.DragDropEffects.None;
            e.Handled=true;
        };
        view.DragLeave+=(_,_)=>view.SetDropHover(false);
        view.Drop+=(_,e)=>{
            view.SetDropHover(false);
            if(e.Data.GetData(System.Windows.DataFormats.FileDrop) is string[] paths) QueuePaths(paths);
            e.Handled=true;
        };
        void Reset(){
            view.CloseResetPrompt();
            autoReceive=false;
            view.Automatic.IsChecked=false;
            lock (pairingGate)
            {
                PairingStore.Reset();
                pairingSecret = [];
                CloseEnrollment();
                Interlocked.Increment(ref pairingGeneration);
            }
            ClearSendQueue();
            DiscardSavedReceive();
            activePeer?.Dispose();
            UpdatePairingStatus();
            SetStatus("Pairing reset. Open Pairing to connect your phone.");
        }
        view.Reset.Click+=(_,_)=>view.ShowResetPrompt();
        view.ConfirmReset.Click+=(_,_)=>Reset();
        var transferFilter = 0;
        void UpdateTransferVisibility()
        {
            bool hasQueued;
            lock (queueGate) hasQueued = retryOffer is not null || !outgoingFiles.IsEmpty;
            var hasActive = transferActive || hasQueued;
            var hasHistory = recent.Count > 0;
            var empty = transferFilter switch { 1 => !hasActive, 2 => !hasHistory, _ => !hasActive && !hasHistory };
            view.EmptyHistory.Visibility = empty ? System.Windows.Visibility.Visible : System.Windows.Visibility.Collapsed;
            view.Choose.Visibility = empty ? System.Windows.Visibility.Collapsed : System.Windows.Visibility.Visible;
            view.QueueCard.Visibility = !empty && transferFilter != 2 && hasQueued ? System.Windows.Visibility.Visible : System.Windows.Visibility.Collapsed;
            view.QueuedFiles.Visibility = !empty && transferFilter != 2 && hasQueued ? System.Windows.Visibility.Visible : System.Windows.Visibility.Collapsed;
            view.HistoryHeading.Visibility = !empty && transferFilter != 1 && hasHistory ? System.Windows.Visibility.Visible : System.Windows.Visibility.Collapsed;
            view.History.Visibility = view.HistoryHeading.Visibility;
        }
        void RefreshDashboard(){
            view.Status.Text=status;
            var connectionProblem = status.Contains("connection failed", StringComparison.OrdinalIgnoreCase)
                || status.Contains("disconnected", StringComparison.OrdinalIgnoreCase)
                || status.Contains("discovery failed", StringComparison.OrdinalIgnoreCase);
            view.ConnectionAlert.Visibility = connectionProblem ? System.Windows.Visibility.Visible : System.Windows.Visibility.Collapsed;
            bool connected;
            lock (peerGate) connected = authenticatedPeer;
            var paired = pairingSecret.Length == 32;
            var state = connected ? "CONNECTED" : !paired ? "PAIRING REQUIRED" :
                wifiStatus == "UNAVAILABLE" ? "UNAVAILABLE" :
                wifiStatus == "DISCONNECTED" ? "DISCONNECTED" :
                wifiStatus == "RECONNECTING" ? "RECONNECTING" : "WAITING";
            view.Connection.Text = state;
            view.DeviceTitle.Text = paired ? "Android phone" : "Pair an Android phone";
            view.OpenPairing.Visibility = paired ? System.Windows.Visibility.Collapsed : System.Windows.Visibility.Visible;
            var palette = state switch {
                "CONNECTED" => ("#142D38", "#74E3CE"),
                "PAIRING REQUIRED" => ("#252B55", "#A4A6FF"),
                "UNAVAILABLE" => ("#3D2029", "#FFB4AB"),
                "DISCONNECTED" => ("#252E3D", "#A9B8CD"),
                _ => ("#302819", "#FCD98A")
            };
            var converter = new System.Windows.Media.BrushConverter();
            view.ConnectionBadge.Background = (System.Windows.Media.Brush)converter.ConvertFromString(palette.Item1)!;
            view.Connection.Foreground = (System.Windows.Media.Brush)converter.ConvertFromString(palette.Item2)!;
            view.SidebarDevice.Text = paired ? "Android phone" : "No paired phone";
            view.SidebarConnection.Text = state switch { "CONNECTED" => "Wi-Fi · Connected", "PAIRING REQUIRED" => "Pairing required", "RECONNECTING" => "Reconnecting…", "DISCONNECTED" => "Disconnected", "UNAVAILABLE" => "Unavailable", _ => "Waiting for phone" };
            view.SidebarConnection.Foreground = view.Connection.Foreground;
            view.Nearby.Text="Bluetooth presence   ·   "+bleStatus;
            view.Code.Text=pairingStatus;
            view.Hint.Text=pairingInstructions;
            view.PairingSubtitle.Text = pairingSecret.Length == 32 ? "This computer is paired with an Android device." : "Scan a temporary QR code or enter an 8-digit code on Android.";
            bool showingQr;
            lock (pairingGate) showingQr = qrSecret is not null && Environment.TickCount64 < enrollmentDeadline && pairingSecret.Length != 32;
            view.QrPreview.Visibility = showingQr ? System.Windows.Visibility.Visible : System.Windows.Visibility.Collapsed;
            if (!showingQr) view.PairingQrImage.Source = null;
            var enrollmentControls = pairingSecret.Length == 32 ? System.Windows.Visibility.Collapsed : System.Windows.Visibility.Visible;
            view.Qr.Visibility = enrollmentControls;
            view.ManualCode.Visibility = enrollmentControls;
            view.Reset.Visibility = pairingSecret.Length == 32 ? System.Windows.Visibility.Visible : System.Windows.Visibility.Collapsed;
            view.PauseSend.Visibility = canPauseSend ? System.Windows.Visibility.Visible : System.Windows.Visibility.Collapsed;
            view.PauseSend.Content = sendPaused ? "Resume sending" : "Pause sending";
            view.Active.Visibility = transferActive && !(view.CurrentPage == 1 && transferFilter == 2) ? System.Windows.Visibility.Visible : System.Windows.Visibility.Collapsed;
            view.Speed.Text=string.IsNullOrEmpty(speed)||meter==0?status:speed;
            if(view.Bar.Value!=meter){
                var from=view.Bar.Value;
                view.Bar.Value=meter;
                if(System.Windows.SystemParameters.ClientAreaAnimation)
                    view.Bar.BeginAnimation(System.Windows.Controls.Primitives.RangeBase.ValueProperty,new System.Windows.Media.Animation.DoubleAnimation(from,meter,TimeSpan.FromMilliseconds(180)){FillBehavior=System.Windows.Media.Animation.FillBehavior.Stop});
            }
            view.Clear.IsEnabled = recent.Count > 0;
            UpdateTransferVisibility();

            var rows=recent.DefaultIfEmpty(new Entry("No recent transfers")).ToArray();
            if(view.History.ItemsSource is not Entry[] old || !old.SequenceEqual(rows))view.History.ItemsSource=rows;
            var overviewRows=rows.Take(3).ToArray();
            if(view.OverviewHistory.ItemsSource is not Entry[] previous || !previous.SequenceEqual(overviewRows))view.OverviewHistory.ItemsSource=overviewRows;
        }
        void UpdateQueue()
        {
            string[] queued;
            lock (queueGate) queued = retryOffer is { } retry ? [retry.File, ..outgoingFiles] : outgoingFiles.ToArray();
            view.SetTransferCount(queued.Length + (transferActive ? 1 : 0));
            var queueRows = queued.Select(path => new QueueEntry(path, queuePaused ? "Paused" : "Queued")).ToArray();
            if (view.QueuedFiles.ItemsSource is not QueueEntry[] oldQueue || !oldQueue.SequenceEqual(queueRows)) view.QueuedFiles.ItemsSource = queueRows;
            var clipboardValue = lastClipboardText;
            var clipboardPreview = string.IsNullOrWhiteSpace(clipboardValue) ? "No clipboard text yet" : clipboardValue.Length > 240 ? clipboardValue[..240] + "…" : clipboardValue;
            if (view.ClipboardPreview.Text != clipboardPreview) view.ClipboardPreview.Text = clipboardPreview;
            if (view.OverviewClipboardPreview.Text != clipboardPreview) view.OverviewClipboardPreview.Text = clipboardPreview;
            view.QueueCount.Text = queued.Length == 0 ? "No files waiting" : $"{queued.Length} waiting · " + string.Join(", ", queued.Take(3).Select(Path.GetFileName)) + (queued.Length > 3 ? " …" : "");
            view.QueuePause.Content = queuePaused ? "\uE768" : "\uE769";
            var queueAction = queuePaused ? "Resume queue" : "Pause queue";
            view.QueuePause.ToolTip = queueAction;
            System.Windows.Automation.AutomationProperties.SetName(view.QueuePause, queueAction);
            view.QueueClear.IsEnabled = queued.Length > 0;
            UpdateTransferVisibility();
        }
        view.QueuePause.Click += (_, _) =>
        {
            lock (queueGate) queuePaused = !queuePaused;
            UpdateQueue();
        };
        view.QueueClear.Click += (_, _) =>
        {
            ClearSendQueue();
            UpdateQueue();
        };
        poll.Tick += (_, _) =>
        {
            UpdateQueue();
            ExpireSavedReceive();
            if (ExpireEnrollment()) UpdatePairingStatus();
        };
        UpdateQueue();
        void ShowTransferFilter(int selected)
        {
            transferFilter = selected;
            RefreshDashboard();
            UpdateTransferVisibility();
            var buttons = new[] { view.FilterAll, view.FilterActive, view.FilterHistory };
            for (var index = 0; index < buttons.Length; index++)
            {
                buttons[index].Background = index == selected
                    ? (System.Windows.Media.Brush)view.Resources["brand"]
                    : (System.Windows.Media.Brush)view.Resources["ThemeButton"];
                buttons[index].Foreground = index == selected
                    ? System.Windows.Media.Brushes.White
                    : (System.Windows.Media.Brush)view.Resources["ThemeText"];
            }
        }
        view.FilterAll.Click += (_, _) => ShowTransferFilter(0);
        view.FilterActive.Click += (_, _) => ShowTransferFilter(1);
        view.FilterHistory.Click += (_, _) => ShowTransferFilter(2);
        ShowTransferFilter(0);
        view.QueuedFiles.AddHandler(System.Windows.Controls.Button.ClickEvent, new System.Windows.RoutedEventHandler((_, e) =>
        {
            if (e.OriginalSource is System.Windows.Controls.Button { DataContext: QueueEntry row } && RemoveQueuedFile(row.FullPath))
            {
                UpdateQueue();
                SetStatus($"Removed {row.FileName} from the send queue.");
            }
        }));
        view.EmptyChoose.Click += (_, _) => ChooseFile();
        view.Clear.Click+=(_,_)=>{recent.Clear();SaveHistory();};
        view.History.AddHandler(System.Windows.Controls.Button.ClickEvent,new System.Windows.RoutedEventHandler((_,e)=>{
            if(e.OriginalSource is not System.Windows.Controls.Button button || button.DataContext is not Entry row || row.Path is not string path)return;
            try {
                if(!File.Exists(path)){MessageBox.Show(window,"The file has moved or is unavailable.");return;}
                if((string)button.Tag=="folder")
                    System.Diagnostics.Process.Start("explorer.exe","/select,\""+path+"\"");
                else if(row.Outgoing) QueuePaths([path]);
                else System.Diagnostics.Process.Start("rundll32.exe","shell32.dll,OpenAs_RunDLL \""+path+"\"");
            } catch(Exception ex) when(ex is IOException or System.ComponentModel.Win32Exception){MessageBox.Show(window,ex.Message);}
        }));
        view.PageChanged += RefreshDashboard;
        refreshUi=RefreshDashboard;
        UpdatePairingStatus();
        RefreshDashboard();
        view.ManualCode.Click += (_, _) =>
        {
            lock (pairingGate)
            {
                if (pairingSecret.Length == 32) return;
                CloseEnrollment();
                manualSecret = Encoding.ASCII.GetBytes(RandomNumberGenerator.GetInt32(100_000_000).ToString("D8"));
                enrollmentDeadline = Environment.TickCount64 + 120_000;
            }
            UpdatePairingStatus();
        };
        view.Qr.Click += (_,_)=>{
            byte[] ticket;
            lock (pairingGate)
            {
                if (pairingSecret.Length == 32) return;
                CloseEnrollment();
                qrSecret = ticket = RandomNumberGenerator.GetBytes(32);
                enrollmentDeadline = Environment.TickCount64 + 120_000;
            }
            using var data=QRCoder.QRCodeGenerator.GenerateQrCode("airbridge:v2:"+Convert.ToBase64String(ticket),QRCoder.QRCodeGenerator.ECCLevel.M);
            using var png=new QRCoder.PngByteQRCode(data);
            using var stream=new MemoryStream(png.GetGraphic(8));
            var image = new System.Windows.Media.Imaging.BitmapImage();
            image.BeginInit();
            image.CacheOption = System.Windows.Media.Imaging.BitmapCacheOption.OnLoad;
            image.StreamSource = stream;
            image.EndInit();
            image.Freeze();
            view.PairingQrImage.Source = image;
            UpdatePairingStatus();
        };
        var lightTray = Microsoft.Win32.Registry.GetValue(
            @"HKEY_CURRENT_USER\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize",
            "AppsUseLightTheme", 0) is int themeValue && themeValue != 0;
        var trayView = new TrayPanel(lightTray);
        using var trayPopup = new Form {
            FormBorderStyle = FormBorderStyle.None, ShowInTaskbar = false, StartPosition = FormStartPosition.Manual,
            TopMost = true, Width = 330, Height = 250, BackColor = lightTray ? Color.FromArgb(248, 250, 252) : Color.FromArgb(17, 24, 39)
        };
        trayPopup.Controls.Add(new System.Windows.Forms.Integration.ElementHost { Dock = DockStyle.Fill, Child = trayView });
        trayPopup.Deactivate += (_, _) => trayPopup.Hide();
        trayView.Open.Click += (_, _) => { trayPopup.Hide(); OpenWindow(); };
        trayView.Send.Click += (_, _) => { trayPopup.Hide(); OpenWindow(); ChooseFile(); };
        trayView.Quit.Click += (_, _) => { trayPopup.Hide(); exitRequested = true; Application.Exit(); };
        trayView.Clipboard.Click += (_, _) =>
        {
            view.Sync.IsChecked = trayView.Clipboard.IsChecked;
            view.OverviewSync.IsChecked = view.Sync.IsChecked;
            SaveClipboardPreference();
        };
        void RefreshTrayPopup()
        {
            bool connected;
            lock (peerGate) connected = authenticatedPeer;
            var trayState = connected ? "CONNECTED" : pairingSecret.Length != 32 ? "PAIRING REQUIRED" : wifiStatus;
            trayView.Connection.Text = trayState switch
            {
                "CONNECTED" => "Local Wi-Fi · Connected",
                "DISCONNECTED" => "Disconnected",
                "RECONNECTING" => "Reconnecting…",
                "UNAVAILABLE" => "Connection needs attention",
                "PAIRING REQUIRED" => "Pairing required",
                _ => "Waiting for connection"
            };
            var dotColor = trayState switch { "CONNECTED" => "#10B981", "DISCONNECTED" => "#94A3B8", "UNAVAILABLE" => "#EF4444", "PAIRING REQUIRED" => "#818CF8", _ => "#FBBF24" };
            trayView.StatusDot.Fill = (System.Windows.Media.Brush)new System.Windows.Media.BrushConverter().ConvertFromString(dotColor)!;
            trayView.Clipboard.IsChecked = clipboardSync;
            var desiredHeight = transferActive ? 320 : 250;
            if (trayPopup.Visible && trayPopup.Height != desiredHeight)
            {
                var area = Screen.FromControl(trayPopup).WorkingArea;
                var bottom = trayPopup.Bottom;
                trayPopup.Height = desiredHeight;
                trayPopup.Top = Math.Clamp(bottom - desiredHeight, area.Top, Math.Max(area.Top, area.Bottom - desiredHeight));
            }
            trayView.ProgressCard.Visibility = transferActive ? System.Windows.Visibility.Visible : System.Windows.Visibility.Collapsed;
            trayView.Progress.Value = meter;
            trayView.ProgressText.Text = string.IsNullOrWhiteSpace(speed) ? "Transfer in progress" : speed;
        }
        using var trayRefresh = new System.Windows.Forms.Timer { Interval = 500 };
        trayRefresh.Tick += (_, _) => { if (trayPopup.Visible) RefreshTrayPopup(); };
        trayRefresh.Start();
        void ShowTrayPopup()
        {
            if (trayPopup.Visible) { trayPopup.Hide(); return; }
            RefreshTrayPopup();
            trayPopup.Height = transferActive ? 320 : 250;
            var area = Screen.FromPoint(Cursor.Position).WorkingArea;
            var gap = Math.Max(8, trayPopup.DeviceDpi * 12 / 96);
            trayPopup.Location = new Point(Math.Max(area.Left, area.Right - trayPopup.Width - gap),
                Math.Max(area.Top, area.Bottom - trayPopup.Height - gap));
            trayPopup.Show();
            trayPopup.Activate();
        }
        trayIcon = BuildTrayIcon();
        window.Icon = trayIcon;
        tray = new NotifyIcon { Text = "AirBridge", Icon = trayIcon, Visible = true };
        tray.MouseClick += (_, e) => { if (e.Button == MouseButtons.Left) OpenWindow(); else if (e.Button == MouseButtons.Right) ShowTrayPopup(); };
        tray.MouseDoubleClick += (_, e) => { if (e.Button == MouseButtons.Left) OpenWindow(); };
        window.FormClosing += (_, e) =>
        {
            if (exitRequested || !minimizeOnClose) return;
            e.Cancel = true;
            window.Hide();
        };
        window.FormClosed += (_, _) => { if (!exitRequested) { exitRequested = true; Application.Exit(); } };
        Application.ApplicationExit += (_, _) => Stop();
        var backgroundMode = args.Contains("--background", StringComparer.OrdinalIgnoreCase);
        _ = window.Handle;
        if (!backgroundMode) window.Show();
        Start();
        Application.Run(new ApplicationContext());
    }

    private static void ConfigureStartup(bool enabled, bool minimized)
    {
        var executable = Environment.ProcessPath;
        if (string.IsNullOrWhiteSpace(executable)) return;
        try
        {
            using var key = Registry.CurrentUser.CreateSubKey(@"Software\Microsoft\Windows\CurrentVersion\Run");
            if (enabled) key?.SetValue("AirBridge", $"\"{executable}\"" + (minimized ? " --background" : ""));
            else key?.DeleteValue("AirBridge", false);
        }
        catch (Exception ex) when (ex is UnauthorizedAccessException or IOException or System.Security.SecurityException)
        { SetStatus("Windows startup setting could not be updated."); }
    }

    private static void OpenWindow()
    {
        if (window is null || window.IsDisposed) return;
        unreadTransferCount = 0;
        RefreshNotificationBadge();
        window.Show();
        window.WindowState = FormWindowState.Normal;
        window.Activate();
    }

    private static System.Drawing.Icon BuildTrayIcon(int badgeCount = 0)
    {
        using var bitmap = new Bitmap(32, 32, System.Drawing.Imaging.PixelFormat.Format32bppArgb);
        using (var graphics = Graphics.FromImage(bitmap))
        {
            DrawWindowsAppGlyph(graphics, new Rectangle(1, 1, 30, 30), Color.FromArgb(240, 244, 248));
            if (badgeCount > 0)
            {
                var badge = new Rectangle(18, 18, 14, 14);
                using var background = new SolidBrush(Color.FromArgb(37, 99, 235));
                using var border = new Pen(Color.FromArgb(15, 23, 42), 1f);
                using var number = new SolidBrush(Color.White);
                using var font = new Font("Segoe UI", badgeCount > 9 ? 5.5f : 7f, FontStyle.Bold);
                using var format = new StringFormat { Alignment = StringAlignment.Center, LineAlignment = StringAlignment.Center };
                graphics.FillEllipse(background, badge);
                graphics.DrawEllipse(border, badge);
                graphics.DrawString(badgeCount > 9 ? "9+" : badgeCount.ToString(), font, number, badge, format);
            }
        }
        var handle = bitmap.GetHicon();
        try { return (System.Drawing.Icon)System.Drawing.Icon.FromHandle(handle).Clone(); }
        finally { DestroyIcon(handle); }
    }

    private static void DrawWindowsAppGlyph(Graphics graphics, Rectangle bounds, Color color)
    {
        graphics.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
        var scale = Math.Min(bounds.Width, bounds.Height) / 32f;
        var ox = bounds.X + (bounds.Width - 32f * scale) / 2f;
        var oy = bounds.Y + (bounds.Height - 32f * scale) / 2f;
        using var pen = new Pen(color, 2.2f * scale)
        {
            StartCap = System.Drawing.Drawing2D.LineCap.Round,
            EndCap = System.Drawing.Drawing2D.LineCap.Round,
            LineJoin = System.Drawing.Drawing2D.LineJoin.Round
        };
        pen.Width = 3.1f * scale;
        graphics.DrawBezier(pen, ox + 6.5f * scale, oy + 16.5f * scale, ox + 9.2f * scale, oy + 8.5f * scale, ox + 22.8f * scale, oy + 8.5f * scale, ox + 25.5f * scale, oy + 16.5f * scale);
        pen.Width = 2.75f * scale;
        graphics.DrawBezier(pen, ox + 11f * scale, oy + 23.75f * scale, ox + 13.8f * scale, oy + 26f * scale, ox + 18.2f * scale, oy + 26f * scale, ox + 21f * scale, oy + 23.75f * scale);
        using var dots = new SolidBrush(color);
        graphics.FillEllipse(dots, ox + 3.25f * scale, oy + 16.75f * scale, 6.5f * scale, 6.5f * scale);
        graphics.FillEllipse(dots, ox + 22.25f * scale, oy + 16.75f * scale, 6.5f * scale, 6.5f * scale);
    }

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool DestroyIcon(IntPtr handle);

    private static async void RestartDiscovery()
    {
        SetStatus("Restarting local discovery…");
        activePeer?.Dispose();
        listener?.Dispose();
        listener = null;
        service = null;
        watcher?.Stop();
        publisher?.Stop();
        watcher = null;
        publisher = null;
        await Task.Delay(250);
        Start();
    }

    private static void Start()
    {
        if (listener is not null) return;
        SetStatus("Starting Wi-Fi discovery…\nStarting BLE advertising and scanning…");
        StartBle();
        _ = StartWifiDiscoveryAsync();
    }

    private static async Task StartWifiDiscoveryAsync()
    {
        try
        {
            listener = new StreamSocketListener();
            listener.ConnectionReceived += OnConnectionReceived;
            await listener.BindServiceNameAsync("42873");
            var host = new HostName($"{Environment.MachineName}.local");
            service = new DnssdServiceInstance("AirBridge Windows._airbridge._tcp.local.", host, 42873);
            var result = await service.RegisterStreamSocketListenerAsync(listener);
            if (result.Status == DnssdRegistrationStatus.Success)
                SetStatus("Wi-Fi discovery active on port 42873\nBLE advertising and scanning\nWaiting for Android peer…");
            else
            {
                listener.Dispose();
                listener = null;
                service = null;
                SetStatus($"Wi-Fi discovery failed: {result.Status}\nBLE advertising and scanning");
            }
        }
        catch (Exception e)
        {
            listener?.Dispose();
            listener = null;
            service = null;
            SetStatus($"Wi-Fi discovery failed: {e.Message}\nBLE advertising and scanning");
        }
    }

    private static async void OnConnectionReceived(StreamSocketListener sender, StreamSocketListenerConnectionReceivedEventArgs args)
    {
        if (!pairingSlots.Wait(0))
        {
            args.Socket.Dispose();
            return;
        }
        var slotHeld = true;
        using var handshakeTimeout = new CancellationTokenSource(TimeSpan.FromSeconds(10));
        var finished = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        bool ownsSession = false;
        var generation = Volatile.Read(ref pairingGeneration);
        try
        {
            SetStatus("Android TCP connected; waiting for pairing hello…", onlyWhenDisconnected: true);
            using var reader = new FrameReader(args.Socket.InputStream);
            using var writer = new DataWriter(args.Socket.OutputStream);
            var hello = await reader.ReadLineAsync(handshakeTimeout.Token);
            if (hello is null) return;
            SetStatus("Android hello received; checking pairing…", onlyWhenDisconnected: true);
            SetStatus("Android connected; checking pairing code…", onlyWhenDisconnected: true);
            using var helloJson = JsonDocument.Parse(hello);
            if (helloJson.RootElement.GetProperty("type").GetString() != "pair_hello")
                throw new InvalidDataException("Pairing handshake required");
            var clientNonce = Convert.FromBase64String(helloJson.RootElement.GetProperty("nonce").GetString() ?? "");
            if (clientNonce.Length != 32) throw new InvalidDataException("Invalid client nonce");
            byte[]? secret;
            bool enrolled;
            lock (pairingGate)
            {
                enrolled = pairingSecret.Length == 32;
                var qr = helloJson.RootElement.TryGetProperty("enrollment", out var mode) && mode.GetString() == "qr";
                secret = enrolled ? pairingSecret
                    : Environment.TickCount64 < enrollmentDeadline ? (qr ? qrSecret : manualSecret) : null;
            }
            if (secret is null)
            {
                await WriteLineAsync(writer, JsonSerializer.Serialize(new { type = "pair_rejected" }));
                return;
            }
            var serverNonce = RandomNumberGenerator.GetBytes(32);
            await WriteLineAsync(writer, JsonSerializer.Serialize(new { type = "challenge", nonce = Convert.ToBase64String(serverNonce) }));
            var auth = await reader.ReadLineAsync(handshakeTimeout.Token) ?? throw new InvalidDataException("Missing pairing proof");
            using var authJson = JsonDocument.Parse(auth);
            if (authJson.RootElement.GetProperty("type").GetString() != "pair_proof")
                throw new InvalidDataException("Invalid pairing proof message");
            var suppliedProof = Convert.FromBase64String(authJson.RootElement.GetProperty("proof").GetString() ?? "");
            var expectedProof = Hmac(secret, Combine(Encoding.UTF8.GetBytes("AirBridge/client-proof/v1"), clientNonce, serverNonce));
            if (!CryptographicOperations.FixedTimeEquals(suppliedProof, expectedProof))
            {
                lock (pairingGate)
                {
                    if (!enrolled && (ReferenceEquals(secret, manualSecret) || ReferenceEquals(secret, qrSecret)) &&
                        ++failedPairingAttempts >= 5) CloseEnrollment();
                }
                UpdatePairingStatus();
                await Task.Delay(500);
                await WriteLineAsync(writer, JsonSerializer.Serialize(new { type = "pair_rejected" }));
                return;
            }

            byte[]? newKey = null;
            lock (pairingGate)
            {
                if (generation != Volatile.Read(ref pairingGeneration)) return;
                if (enrolled)
                {
                    if (!ReferenceEquals(secret, pairingSecret)) return;
                }
                else
                {
                    if (pairingSecret.Length != 0 || Environment.TickCount64 >= enrollmentDeadline ||
                        !(ReferenceEquals(secret, qrSecret) || ReferenceEquals(secret, manualSecret))) return;
                    newKey = RandomNumberGenerator.GetBytes(32);
                    PairingStore.MarkPaired(newKey);
                    pairingSecret = newKey;
                    CloseEnrollment();
                }
            }
            pairingSlots.Release();
            slotHeld = false;
            StreamSocket? previousPeer;
            Task previousFinished;
            lock (peerGate)
            {
                previousPeer = activePeer;
                previousFinished = activePeerFinished?.Task ?? Task.CompletedTask;
                activePeer = args.Socket;
                authenticatedPeer = false;
                activePeerFinished = finished;
            }
            previousPeer?.Dispose();
            await previousFinished;
            lock (peerGate)
            {
                if (!ReferenceEquals(activePeer, args.Socket) || generation != Volatile.Read(ref pairingGeneration)) return;
                ownsSession = true;
            }

            var serverProof = Hmac(secret, Combine(Encoding.UTF8.GetBytes("AirBridge/server-proof/v1"), clientNonce, serverNonce));
            await WriteLineAsync(writer, JsonSerializer.Serialize(new { type = "pair_ok", proof = Convert.ToBase64String(serverProof) }));
            var sessionKey = Hmac(secret, Combine(Encoding.UTF8.GetBytes("AirBridge/session-key/v1"), clientNonce, serverNonce));
            if (newKey is not null)
                await WriteEncryptedAsync(writer, sessionKey, JsonSerializer.Serialize(new { type = "pair_key", key = Convert.ToBase64String(newKey) }));
            lock (peerGate) authenticatedPeer = ReferenceEquals(activePeer, args.Socket);
            UpdatePairingStatus();
            SetStatus($"Connected to Android\nAuthenticated, encrypted session\nBLE peer: {(nearby ? "nearby" : "not detected")}");
            while (true)
            {
                if (generation != Volatile.Read(ref pairingGeneration)) break;
                var frame = await reader.ReadLineAsync();
                if (frame is null) break;
                var message = DecryptFrame(frame, sessionKey);
                using var parsedMessage = JsonDocument.Parse(message);
                var messageType = parsedMessage.RootElement.TryGetProperty("type", out var typeElement) ? typeElement.GetString() : null;
                if (messageType == "ping")
                {
                    if (TryTakeFile(out var filePath, out var isRetry, out var resumeId, out var attempts))
                    {
                        SetTransferActive(true);
                        try { await SendFileAsync(reader, writer, sessionKey, filePath, resumeId); }
                        catch (OfferDisconnectedException) when ((!isRetry || resumeId is not null && attempts < 3) && !cancelRequested && generation == Volatile.Read(ref pairingGeneration))
                        {
                            lock (queueGate) retryOffer = new RetryOffer(filePath, resumeId, attempts + 1, Environment.TickCount64 + 2000L * (attempts + 1));
                            throw;
                        }
                        catch (ResumeDisconnectedException ex) when (attempts < 3 && !cancelRequested && generation == Volatile.Read(ref pairingGeneration))
                        {
                            lock (queueGate) retryOffer = new RetryOffer(filePath, ex.TransferId, attempts + 1, Environment.TickCount64 + 2000L * (attempts + 1));
                            SetStatus($"Reconnecting to resume {Path.GetFileName(filePath)}");
                            throw;
                        }
                        catch (Exception ex) {
                            var reason=cancelRequested?"Canceled":$"Send interrupted ({ex.GetType().Name})";
                            window?.BeginInvoke(()=>Record($"{reason} · {Path.GetFileName(filePath)}",filePath,true));
                            throw;
                        }
                        SetTransferActive(false);
                    }
                    await WriteEncryptedAsync(writer, sessionKey, "{\"version\":1,\"type\":\"pong\"}");
                    while (outgoingClipboard.TryDequeue(out var text))
                        await WriteEncryptedAsync(writer, sessionKey, JsonSerializer.Serialize(new { version = 1, type = "clipboard.update", text }));
                }
                else if (messageType == "clipboard.update")
                {
                    if (clipboardReceive)
                    {
                        var text = parsedMessage.RootElement.GetProperty("text").GetString() ?? "";
                        if (text.Length > 0 && text.Length <= 64 * 1024)
                        {
                            lastClipboardText = text;
                            if (window is not null && !window.IsDisposed) window.BeginInvoke(() =>
                            {
                                try { Clipboard.SetText(text); } catch (ExternalException) { }
                            });
                        }
                    }
                }
                else if (messageType == "transfer.offer")
                {
                    SetTransferActive(true);
                    await ReceiveFileAsync(reader, writer, sessionKey, parsedMessage.RootElement.Clone());
                    SetTransferActive(false);
                }
            }
            SetStatus("Android disconnected\nWi-Fi discovery remains active");
        }
        catch (Exception e)
        {
            if (ownsSession && cancelRequested)
            {
                cancelRequested = false;
                SetStatus("Transfer canceled. Reconnecting to Android…");
            }
            else SetStatus($"Peer connection failed: {e.GetType().Name}: {e.Message}", onlyWhenDisconnected: !ownsSession);
        }
        finally
        {
            try
            {
                if (ownsSession) SetTransferActive(false);
                args.Socket.Dispose();
            }
            finally
            {
                lock (peerGate)
                {
                    if (ReferenceEquals(activePeer, args.Socket))
                    {
                        activePeer = null;
                        authenticatedPeer = false;
                        activePeerFinished = null;
                    }
                }
                if (ownsSession) SetStatus(status);
                if (slotHeld) pairingSlots.Release();
                finished.TrySetResult();
            }
        }
    }

    private static byte[] Hmac(byte[] key, byte[] value) => HMACSHA256.HashData(key, value);

    private static byte[] Combine(params byte[][] values)
    {
        var combined = new byte[values.Sum(value => value.Length)];
        var offset = 0;
        foreach (var value in values) { System.Buffer.BlockCopy(value, 0, combined, offset, value.Length); offset += value.Length; }
        return combined;
    }

    private static bool IsTransportDisconnect(Exception error) =>
        error is IOException or COMException or OperationCanceledException or ObjectDisposedException ||
        global::Windows.Networking.Sockets.SocketError.GetStatus(error.HResult) != SocketErrorStatus.Unknown;

    private static async Task WriteLineAsync(DataWriter writer, string line)
    {
        writer.WriteString(line + "\n");
        await writer.StoreAsync();
    }

    private static async Task WriteEncryptedAsync(DataWriter writer, byte[] key, string message)
    {
        var nonce = RandomNumberGenerator.GetBytes(12);
        var plaintext = Encoding.UTF8.GetBytes(message);
        var ciphertext = new byte[plaintext.Length];
        var tag = new byte[16];
        using (var aes = new AesGcm(key, 16)) aes.Encrypt(nonce, plaintext, ciphertext, tag, Encoding.UTF8.GetBytes("AirBridge/v1"));
        await WriteLineAsync(writer, JsonSerializer.Serialize(new { type = "secure", data = Convert.ToBase64String(Combine(nonce, ciphertext, tag)) }));
    }

    private static async Task WriteCompactChunkAsync(DataWriter writer, byte[] key, byte[] context, int sequence, byte[] source, int count)
    {
        var plaintext = new byte[4 + count];
        BinaryPrimitives.WriteInt32BigEndian(plaintext, sequence);
        source.AsSpan(0, count).CopyTo(plaintext.AsSpan(4));
        var frame = new byte[12 + plaintext.Length + 16];
        RandomNumberGenerator.Fill(frame.AsSpan(0, 12));
        using var aes = new AesGcm(key, 16);
        aes.Encrypt(frame.AsSpan(0, 12), plaintext, frame.AsSpan(12, plaintext.Length), frame.AsSpan(12 + plaintext.Length, 16), context);
        await WriteLineAsync(writer, "!" + Convert.ToBase64String(frame));
    }

    private static ReadOnlyMemory<byte> ReadCompactChunk(string line, byte[] key, byte[] context, int sequence, int chunkSize)
    {
        var frame = Convert.FromBase64String(line[1..]);
        if (frame.Length < 33 || frame.Length > chunkSize + 32)
            throw new InvalidDataException("Invalid compact chunk length");
        var plaintext = new byte[frame.Length - 28];
        using var aes = new AesGcm(key, 16);
        aes.Decrypt(frame.AsSpan(0, 12), frame.AsSpan(12, plaintext.Length), frame.AsSpan(frame.Length - 16), plaintext, context);
        if (BinaryPrimitives.ReadInt32BigEndian(plaintext) != sequence)
            throw new InvalidDataException("File chunk sequence is invalid");
        return plaintext.AsMemory(4);
    }

    private sealed record ReceiveCheckpoint(string Identity, string Path, DateTime Until, string Id, string Destination, bool Overwrite);
    private static ReceiveCheckpoint? savedReceive;

    private static void DiscardSavedReceive()
    {
        if (Interlocked.Exchange(ref savedReceive, null) is { } saved) TryDeletePartial(saved.Path);
    }

    private static void ExpireSavedReceive()
    {
        var saved = Volatile.Read(ref savedReceive);
        if (saved is not null && saved.Until <= DateTime.UtcNow &&
            ReferenceEquals(Interlocked.CompareExchange(ref savedReceive, null, saved), saved))
            TryDeletePartial(saved.Path);
    }
    private static void TryDeletePartial(string path)
    {
        try { File.Delete(path); }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }
    }

    private static async Task ReceiveFileAsync(FrameReader reader, DataWriter writer, byte[] key, JsonElement offer)
    {
        var id = offer.GetProperty("id").GetString() ?? throw new InvalidDataException("File offer has no ID");
        var name = Path.GetFileName(offer.GetProperty("name").GetString() ?? "file");
        var size = offer.GetProperty("size").GetInt64();
        var chunkSize = ChunkSize(offer);
        var compactChunks = offer.TryGetProperty("compactChunks", out var compact) && compact.ValueKind == JsonValueKind.True;
        var chunkContext = Encoding.UTF8.GetBytes($"AirBridge/chunk/v2:{id}");
        var expectedHash = offer.GetProperty("sha256").GetString() ?? "";
        if (!Guid.TryParse(id, out _) || size < 0 || expectedHash.Length != 64)
            throw new InvalidDataException("File offer is invalid");

        var generation = Volatile.Read(ref pairingGeneration);
        var resumable = offer.TryGetProperty("resume", out var capability) && capability.ValueKind == JsonValueKind.True;
        var identity = $"{generation}:{size}:{expectedHash}:{name}";
        var resumeOnly = offer.TryGetProperty("resumeOnly", out var retry) && retry.ValueKind == JsonValueKind.True;
        var negotiated = offer.TryGetProperty("autoResume", out var support) && support.ValueKind == JsonValueKind.True;
        var checkpoint = Interlocked.Exchange(ref savedReceive, null);
        var automatic = false;
        string? destination;
        ReceiveCheckpoint? approved;
        try
        {
            if (checkpoint is not null &&
                (!resumable || checkpoint.Identity != identity || checkpoint.Until <= DateTime.UtcNow))
            {
                TryDeletePartial(checkpoint.Path);
                checkpoint = null;
            }

            approved = resumeOnly && negotiated && checkpoint?.Id == id ? checkpoint : null;
            automatic = checkpoint is null && autoReceive && Directory.Exists(receiveFolder) &&
                name.Length is > 0 and < 180 && name.IndexOfAny(Path.GetInvalidFileNameChars()) < 0 &&
                !name.EndsWith(".") && !name.EndsWith(" ");
            destination = resumeOnly ? approved?.Destination
                : automatic ? Path.Combine(receiveFolder, Guid.NewGuid().ToString("N") + "-" + name)
                : await RequestIncomingFileDestinationAsync(name, size);
            if (destination is null || generation != Volatile.Read(ref pairingGeneration) || cancelRequested)
            {
                if (checkpoint is not null) TryDeletePartial(checkpoint.Path);
                if (!cancelRequested) await WriteEncryptedAsync(writer, key, JsonSerializer.Serialize(new { version = 1, type = "transfer.reject", id }));
                return;
            }
        }
        catch
        {
            if (checkpoint is not null) TryDeletePartial(checkpoint.Path);
            throw;
        }

        var temporary = checkpoint?.Path ?? (destination + ".airbridge-" + Guid.NewGuid().ToString("N") + ".part");
        bool keepPartial = false;
        long received = 0;
        try
        {
            await using var output = new FileStream(temporary, FileMode.OpenOrCreate, FileAccess.ReadWrite, FileShare.None, 64 * 1024, useAsync: true);
            using var hash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
            var prefixBuffer = new byte[64 * 1024];
            if (output.Length > size) throw new InvalidDataException("Saved file exceeds the offered size");
            while (true)
            {
                var count = await output.ReadAsync(prefixBuffer);
                if (count == 0) break;
                hash.AppendData(prefixBuffer, 0, count);
                received += count;
            }
            var prefix = Convert.ToHexString(hash.GetCurrentHash()).ToLowerInvariant();
            try
            {
                await WriteEncryptedAsync(writer, key, JsonSerializer.Serialize(new { version = 1, type = "transfer.accept", id, offset = received, prefix, autoResume = negotiated, maxChunkBytes = chunkSize, compactChunks }));
            }
            catch (Exception ex) when (checkpoint is not null && IsTransportDisconnect(ex))
            {
                keepPartial = received > 0;
                throw;
            }
            long resumeOffset = received;
            long started = Environment.TickCount64, nextProgress = 0;
            var sequence = 0;
            while (true)
            {
                string? next;
                try { next = await reader.ReadLineAsync(); }
                catch (Exception ex) when (resumable && IsTransportDisconnect(ex))
                {
                    keepPartial = received > 0;
                    throw;
                }
                if (next is null)
                {
                    keepPartial = resumable && received > 0;
                    throw new IOException("Android disconnected during file transfer");
                }
                var compactFrame = next.StartsWith('!');
                if (compactFrame && !compactChunks) throw new InvalidDataException("Compact chunks were not negotiated");
                using var record = compactFrame ? null : JsonDocument.Parse(DecryptFrame(next, key));
                var root = record?.RootElement ?? default;
                if (!compactFrame && root.GetProperty("id").GetString() != id) throw new InvalidDataException("File transfer ID changed mid-stream");
                var type = compactFrame ? "transfer.chunk" : root.GetProperty("type").GetString();
                if (type == "transfer.wait" && negotiated) continue;
                if (type == "transfer.chunk")
                {
                    ReadOnlyMemory<byte> bytes;
                    if (compactFrame) bytes = ReadCompactChunk(next, key, chunkContext, sequence, chunkSize);
                    else
                    {
                        if (root.GetProperty("sequence").GetInt32() != sequence) throw new InvalidDataException("File chunk sequence is invalid");
                        bytes = Convert.FromBase64String(root.GetProperty("data").GetString() ?? "");
                    }
                    sequence++;
                    if (bytes.Length == 0 || bytes.Length > chunkSize || bytes.Length > size - received) throw new InvalidDataException("Invalid file chunk size");
                    await output.WriteAsync(bytes);
                    hash.AppendData(bytes.Span);
                    received += bytes.Length;
                    if (Environment.TickCount64 >= nextProgress || received == size)
                    {
                        nextProgress = Environment.TickCount64 + 250;
                        Progress(name, received, size, started, resumeOffset);
                        SetStatus(resumeOffset > 0
                            ? $"Receiving {name}: {FormatProgress(received, size)} · resumed at {FormatSize(resumeOffset)}"
                            : $"Receiving {name}: {FormatProgress(received, size)}");
                    }
                }
                else if (type == "transfer.complete")
                {
                    var actualHash = Convert.ToHexString(hash.GetHashAndReset()).ToLowerInvariant();
                    if (received != size || root.GetProperty("size").GetInt64() != size || !CryptographicOperations.FixedTimeEquals(Encoding.ASCII.GetBytes(expectedHash.ToLowerInvariant()), Encoding.ASCII.GetBytes(actualHash)))
                        throw new InvalidDataException("File size or SHA-256 verification failed");
                    await output.FlushAsync();
                    await output.DisposeAsync();
                    File.Move(temporary, destination, approved?.Overwrite ?? !automatic);
                    await WriteEncryptedAsync(writer, key, JsonSerializer.Serialize(new { version = 1, type = "transfer.complete_ack", id }));
                    SetStatus($"Received {name} ({FormatSize(size)})\nAuthenticated, encrypted session");
                    NotifyFileTransfer("File received", $"{name} · {FormatSize(size)} received and verified.",destination,false);
                    return;
                }
                else if (type == "transfer.cancel") throw new IOException("Android cancelled the file transfer");
                else throw new InvalidDataException("Unexpected file transfer message");
            }
        }
        finally
        {
            if (keepPartial && !cancelRequested && generation == Volatile.Read(ref pairingGeneration))
                {
                var next = new ReceiveCheckpoint(identity, temporary, DateTime.UtcNow.AddMinutes(10), id, destination, approved?.Overwrite ?? !automatic);
                var previous = Interlocked.Exchange(ref savedReceive, next);
                if (previous is not null) TryDeletePartial(previous.Path);
                if ((cancelRequested || exitRequested || generation != Volatile.Read(ref pairingGeneration)) &&
                    ReferenceEquals(Interlocked.CompareExchange(ref savedReceive, null, next), next))
                    TryDeletePartial(next.Path);
            }
            else TryDeletePartial(temporary);
        }
    }

    private static Task<string?> RequestIncomingFileDestinationAsync(string name, long size)
    {
        var decision = new TaskCompletionSource<string?>(TaskCreationOptions.RunContinuationsAsynchronously);
        void ShowOffer()
        {
            var appWindow = window;
            if (appWindow is null || appWindow.IsDisposed)
            {
                decision.TrySetResult(null);
                return;
            }

            TransferToastForm? toast = null;
            toast = new TransferToastForm(
                "Incoming file from Android",
                $"{name} · {FormatSize(size)}",
                "Choose save location",
                () =>
                {
                    OpenWindow();
                    using var dialog = new System.Windows.Forms.SaveFileDialog { FileName = name, Title = "Choose where to save the file", InitialDirectory = receiveFolder };
                    decision.TrySetResult(dialog.ShowDialog(appWindow) == DialogResult.OK ? dialog.FileName : null);
                    toast?.Close();
                },
                dismissAfterMs: 120_000);
            incomingOfferToast = toast;
            transferToasts.Add(toast);
            toast.FormClosed += (_, _) =>
            {
                transferToasts.Remove(toast);
                if (ReferenceEquals(incomingOfferToast, toast)) incomingOfferToast = null;
                PositionTransferToasts();
                decision.TrySetResult(null);
            };
            PositionTransferToasts();
            toast.Show();
        }

        var appWindow = window;
        if (appWindow is null || appWindow.IsDisposed) decision.TrySetResult(null);
        else if (appWindow.InvokeRequired) appWindow.BeginInvoke(ShowOffer);
        else ShowOffer();
        return decision.Task;
    }

    private static async Task SendFileAsync(FrameReader reader, DataWriter writer, byte[] key, string path, string? resumeId)
    {
        var info = new FileInfo(path);
        if (!info.Exists)
        {
            window?.BeginInvoke(()=>Record($"Missing · {info.Name}",path,true));
            SetStatus("File send skipped: file is missing");
            return;
        }
        var id = resumeId ?? Guid.NewGuid().ToString();
        string sha256;
        await using (var source = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read, 64 * 1024, useAsync: true))
            sha256 = Convert.ToHexString(await SHA256.HashDataAsync(source)).ToLowerInvariant();
        var name = Path.GetFileName(path);
        try
        {
            await WriteEncryptedAsync(writer, key, JsonSerializer.Serialize(new { version = 1, type = "transfer.offer", id, name, size = info.Length, sha256, resume = true, autoResume = true, resumeOnly = resumeId is not null, maxChunkBytes = TransferChunkSize, compactChunks = true }));
        }
        catch (Exception ex) when (IsTransportDisconnect(ex)) { throw new OfferDisconnectedException(); }
        var negotiated = false;
        var chunkSize = LegacyChunkSize;
        var compactChunks = false;
        var chunkContext = Encoding.UTF8.GetBytes($"AirBridge/chunk/v2:{id}");
        long offset = 0;
        string? prefix = null;
        while (true)
        {
            string line;
            try { line = await reader.ReadLineAsync() ?? throw new OfferDisconnectedException(); }
            catch (Exception ex) when (IsTransportDisconnect(ex)) { throw new OfferDisconnectedException(); }
            using var response = JsonDocument.Parse(DecryptFrame(line, key));
            var root = response.RootElement;
            var type = root.GetProperty("type").GetString();
            if (type == "clipboard.update")
            {
                if (clipboardReceive)
                {
                    var text = root.GetProperty("text").GetString() ?? "";
                    if (text.Length > 0 && text.Length <= 64 * 1024)
                    {
                        lastClipboardText = text;
                        if (window is not null && !window.IsDisposed) window.BeginInvoke(() => { try { Clipboard.SetText(text); } catch (ExternalException) { } });
                    }
                }
                continue;
            }
            if (root.GetProperty("id").GetString() != id) throw new InvalidDataException("Android responded to a different file offer");
            if (type == "transfer.reject") { window?.BeginInvoke(()=>Record($"Declined · {name}",path,true)); SetStatus($"Android declined {name}"); return; }
            if (type == "transfer.accept")
            {
                chunkSize = ChunkSize(root);
                compactChunks = root.TryGetProperty("compactChunks", out var compact) && compact.ValueKind == JsonValueKind.True;
                negotiated = root.TryGetProperty("autoResume", out var support) && support.ValueKind == JsonValueKind.True;
                offset = root.TryGetProperty("offset", out var savedOffset) ? savedOffset.GetInt64() : 0;
                prefix = root.TryGetProperty("prefix", out var savedPrefix) ? savedPrefix.GetString() : null;
                break;
            }
            throw new InvalidDataException("Unexpected Android file-transfer response");
        }

        await using (var source = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read, chunkSize, useAsync: true))
        {
            var buffer = new byte[chunkSize];
            var sequence = 0;
            if (offset < 0 || offset > info.Length) throw new InvalidDataException("Invalid resume offset");
            if (offset > 0)
            {
                using var digest = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
                while (source.Position < offset)
                {
                    var count = await source.ReadAsync(buffer.AsMemory(0, (int)Math.Min(buffer.Length, offset - source.Position)));
                    if (count == 0) throw new IOException("Source changed during transfer");
                    digest.AppendData(buffer, 0, count);
                }
                if (!string.Equals(prefix, Convert.ToHexString(digest.GetHashAndReset()), StringComparison.OrdinalIgnoreCase))
                {
                    await WriteEncryptedAsync(writer, key, JsonSerializer.Serialize(new { version = 1, type = "transfer.cancel", id }));
                    throw new IOException("Saved data did not match the selected file. Send it again to start over.");
                }
            }
            long sent = offset;
            canPauseSend = negotiated;
            window?.BeginInvoke(() => refreshUi?.Invoke());
            long started = Environment.TickCount64, nextProgress = 0;
            while (true)
            {
                while (sendPaused && !cancelRequested)
                {
                    try
                    {
                        await WriteEncryptedAsync(writer, key, JsonSerializer.Serialize(new { version = 1, type = "transfer.wait", id }));
                        for (var i = 0; i < 10 && sendPaused && !cancelRequested; i++) await Task.Delay(100);
                    }
                    catch (Exception ex) when (IsTransportDisconnect(ex))
                    {
                        throw new ResumeDisconnectedException(id, ex);
                    }
                }
                var count = await source.ReadAsync(buffer);
                if (count == 0) break;
                sent += count;
                try
                {
                    if (compactChunks)
                        await WriteCompactChunkAsync(writer, key, chunkContext, sequence++, buffer, count);
                    else
                        await WriteEncryptedAsync(writer, key, JsonSerializer.Serialize(new { version = 1, type = "transfer.chunk", id, sequence = sequence++, data = Convert.ToBase64String(buffer, 0, count) }));
                }
                catch (Exception ex) when (negotiated && IsTransportDisconnect(ex))
                {
                    throw new ResumeDisconnectedException(id, ex);
                }
                if (Environment.TickCount64 >= nextProgress || sent == info.Length)
                {
                    nextProgress = Environment.TickCount64 + 250;
                    Progress(name, sent, info.Length, started, offset);
                    SetStatus(offset > 0
                        ? $"Sending {name}: {FormatProgress(sent, info.Length)} · resumed at {FormatSize(offset)}"
                        : $"Sending {name}: {FormatProgress(sent, info.Length)}");
                }
            }
            if (sent != info.Length) throw new IOException("The selected file changed during transfer");
        }
        try
        {
            await WriteEncryptedAsync(writer, key, JsonSerializer.Serialize(new { version = 1, type = "transfer.complete", id, size = info.Length }));
        }
        catch (Exception ex) when (negotiated && IsTransportDisconnect(ex))
        {
            throw new ResumeDisconnectedException(id, ex);
        }
        var ackLine = await reader.ReadLineAsync() ?? throw new IOException("Android disconnected before confirming the file");
        using var ack = JsonDocument.Parse(DecryptFrame(ackLine, key));
        if (ack.RootElement.GetProperty("type").GetString() != "transfer.complete_ack" || ack.RootElement.GetProperty("id").GetString() != id)
            throw new InvalidDataException("Android did not confirm the file");
        SetStatus($"Sent {name} ({FormatSize(info.Length)})\nAuthenticated, encrypted session");
        NotifyFileTransfer("File sent", $"{name} · {FormatSize(info.Length)} sent to Android.",path,true);
    }

    private static string DecryptFrame(string frame, byte[] key)
    {
        using var json = JsonDocument.Parse(frame);
        if (json.RootElement.GetProperty("type").GetString() != "secure") throw new InvalidDataException("Encrypted message required");
        var bytes = Convert.FromBase64String(json.RootElement.GetProperty("data").GetString() ?? "");
        if (bytes.Length < 28) throw new InvalidDataException("Encrypted message is too short");
        var plaintext = new byte[bytes.Length - 28];
        using (var aes = new AesGcm(key, 16)) aes.Decrypt(bytes.AsSpan(0, 12), bytes.AsSpan(12, plaintext.Length), bytes.AsSpan(bytes.Length - 16, 16), plaintext, Encoding.UTF8.GetBytes("AirBridge/v1"));
        return Encoding.UTF8.GetString(plaintext);
    }

    // Caller holds pairingGate.
    private static void CloseEnrollment()
    {
        qrSecret = null;
        manualSecret = null;
        enrollmentDeadline = 0;
        failedPairingAttempts = 0;
    }

    private static bool ExpireEnrollment()
    {
        lock (pairingGate)
        {
            if (enrollmentDeadline == 0 || Environment.TickCount64 < enrollmentDeadline) return false;
            CloseEnrollment();
            return true;
        }
    }

    private static void UpdatePairingStatus()
    {
        string value, instruction;
        lock (pairingGate)
        {
            var paired = pairingSecret.Length == 32;
            var code = manualSecret is null ? null : Encoding.ASCII.GetString(manualSecret);
            value = paired ? "Already paired" : code is not null ? $"{code[..4]}  {code[4..]}" : qrSecret is not null ? "Scan QR code" : "Pair your Android phone";
            instruction = paired ? "Reset pairing to connect a different phone."
                : code is not null ? "Enter this code on a trusted Wi-Fi network. It expires after two minutes."
                : qrSecret is not null ? "Scan this one-time code with AirBridge on Android. It expires after two minutes."
                : "Generate a one-time QR code or a temporary manual code.";
        }
        void Apply()
        {
            pairingStatus=value;
            pairingInstructions=instruction;
            refreshUi?.Invoke();
        }
        if (window?.InvokeRequired==true) window.BeginInvoke(Apply);
        else Apply();
    }

    private sealed class FrameReader(IInputStream stream) : IDisposable
    {
        private readonly DataReader reader = new(stream) { InputStreamOptions = InputStreamOptions.Partial };
        private readonly byte[] fullBlock = new byte[64 * 1024];
        private readonly MemoryStream line = new();
        private byte[] block = [];
        private int cursor;

        public async Task<string?> ReadLineAsync(CancellationToken cancellationToken = default)
        {
            line.SetLength(0);
            while (true)
            {
                if (cursor == block.Length)
                {
                    var size = (int)await reader.LoadAsync((uint)fullBlock.Length).AsTask(cancellationToken);
                    if (size == 0) return null;
                    block = size == fullBlock.Length ? fullBlock : new byte[size];
                    reader.ReadBytes(block);
                    cursor = 0;
                }
                var newline = Array.IndexOf(block, (byte)'\n', cursor);
                var end = newline < 0 ? block.Length : newline;
                if (line.Length + end - cursor > MaxFrameBytes)
                    throw new InvalidDataException("Peer message exceeded the frame limit");
                line.Write(block, cursor, end - cursor);
                cursor = newline < 0 ? end : end + 1;
                if (newline >= 0)
                    return Encoding.UTF8.GetString(line.GetBuffer(), 0, (int)line.Length).TrimEnd('\r');
            }
        }

        public void Dispose()
        {
            reader.Dispose();
            line.Dispose();
        }
    }

    private static void StartBle()
    {
        try
        {
            var advertisement = new BluetoothLEAdvertisement();
            advertisement.ServiceUuids.Add(ServiceUuid);
            publisher = new BluetoothLEAdvertisementPublisher(advertisement);
            publisher.Start();
            watcher = new BluetoothLEAdvertisementWatcher { ScanningMode = BluetoothLEScanningMode.Active };
            watcher.Received += (_, args) =>
            {
                if (!args.Advertisement.ServiceUuids.Contains(ServiceUuid)) return;
                nearby = true;
                SetStatus("Wi-Fi TCP listener active\nAirBridge BLE peer detected");
            };
            watcher.Start();
        }
        catch (Exception e) { SetStatus($"BLE unavailable: {e.Message}\nWi-Fi TCP listening on port 42873"); }
    }

    private static void SetStatus(string value, bool onlyWhenDisconnected = false)
    {
        void Apply()
        {
            if (onlyWhenDisconnected) { lock (peerGate) { if (authenticatedPeer) return; } }
            var lines = value.Split(['\r', '\n'], StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
            status = lines.Length > 1 ? $"{lines[0]} · {lines[1]}" : value;
            var lower = value.ToLowerInvariant().Replace("wi-fi", "wifi");
            if (lower.Contains("connected to android"))
                wifiStatus="CONNECTED";
            else if (lower.Contains("wifi discovery active") || lower.Contains("wifi tcp listener active"))
                wifiStatus="LISTENING";
            else if (lower.Contains("wifi discovery failed"))
                wifiStatus="UNAVAILABLE";
            else if (lower.Contains("retry") || lower.Contains("reconnect"))
                wifiStatus="RECONNECTING";
            else if (lower.Contains("disconnected"))
                wifiStatus="DISCONNECTED";
            if (lower.Contains("ble unavailable"))
                bleStatus="UNAVAILABLE";
            else if (nearby || lower.Contains("ble peer detected"))
                bleStatus="READY · NEARBY";
            refreshUi?.Invoke();
        }
        if (window?.InvokeRequired==true) window.BeginInvoke(Apply);
        else Apply();
    }

    private static void NotifyFileTransfer(string title, string message,string path,bool outgoing)
    {
        var appWindow = window;
        if (appWindow is null || appWindow.IsDisposed) return;
        void Show()
        {
            unreadTransferCount++;
            RefreshNotificationBadge();
            Record($"{title} · {message}",path,outgoing);
            var toast = new TransferToastForm(title, message);
            transferToasts.Add(toast);
            toast.FormClosed += (_, _) => { transferToasts.Remove(toast); PositionTransferToasts(); };
            PositionTransferToasts();
            toast.Show();
        }
        if (appWindow.InvokeRequired) appWindow.BeginInvoke(Show);
        else Show();
    }

    private static void SetTransferActive(bool active)
    {
        if (!active) { canPauseSend = false; sendPaused = false; }
        transferActive = active;
        var appWindow = window;
        if (appWindow is null || appWindow.IsDisposed) return;
        void Update()
        {
            if(!active){meter=0;speed="";}
            refreshUi?.Invoke();
        }
        if (appWindow.InvokeRequired) appWindow.BeginInvoke(Update);
        else Update();
    }

    private static void CancelCurrentTransfer()
    {
        if (!transferActive) return;
        cancelRequested = true;
        DiscardSavedReceive();
        ClearSendQueue();
        SetStatus("Canceling transfer and deleting partial data…");
        incomingOfferToast?.Close();
        activePeer?.Dispose();
    }

    private static void RefreshNotificationBadge()
    {
        var next = BuildTrayIcon(unreadTransferCount);
        var previous = trayIcon;
        trayIcon = next;
        if (tray is not null)
        {
            tray.Icon = next;
            tray.Text = unreadTransferCount == 0 ? "AirBridge" : $"AirBridge · {Math.Min(unreadTransferCount, 999)} new file alert(s)";
        }
        if (window is { IsDisposed: false }) window.Icon = next;
        previous?.Dispose();
    }

    private static void PositionTransferToasts()
    {
        var area = Screen.PrimaryScreen?.WorkingArea ?? new Rectangle(0, 0, 1280, 720);
        var visible = transferToasts.Where(toast => !toast.IsDisposed).ToList();
        for (var index = 0; index < visible.Count; index++)
        {
            var toast = visible[index];
            toast.Location = new Point(area.Right - toast.Width - 20, area.Bottom - toast.Height - 20 - index * (toast.Height + 8));
        }
    }

    private sealed class TransferToastForm : Form
    {
        public TransferToastForm(string title, string message, string? actionLabel = null, Action? onAction = null, int dismissAfterMs = 7000)
        {
            FormBorderStyle = FormBorderStyle.None;
            ShowInTaskbar = false;
            StartPosition = FormStartPosition.Manual;
            TopMost = true;
            Size = new Size(370, actionLabel is null ? 108 : 140);
            BackColor = Color.White;
            Font = new Font("Segoe UI", 9f);

            var accent = new Panel { Dock = DockStyle.Left, Width = 4, BackColor = Color.FromArgb(37, 99, 235) };
            var heading = new Label { Text = title, Location = new Point(18, 14), Size = new Size(292, 24), Font = new Font("Segoe UI Semibold", 10f), ForeColor = Color.FromArgb(15, 23, 42) };
            var detail = new Label { Text = message, Location = new Point(18, 43), Size = new Size(328, actionLabel is null ? 48 : 38), Font = new Font("Segoe UI", 9f), ForeColor = Color.FromArgb(71, 85, 105), AutoEllipsis = true };
            var close = new Button { Text = "×", Location = new Point(338, 8), Size = new Size(24, 24), FlatStyle = FlatStyle.Flat, BackColor = Color.White, ForeColor = Color.FromArgb(100, 116, 139), Font = new Font("Segoe UI", 12f), TabStop = false };
            close.FlatAppearance.BorderSize = 0;
            close.Click += (_, _) => Close();
            Controls.AddRange([accent, heading, detail, close]);
            if (actionLabel is not null && onAction is not null)
            {
                var action = new Button { Text = actionLabel, Location = new Point(18, 88), Size = new Size(176, 30), FlatStyle = FlatStyle.Flat, BackColor = Color.FromArgb(239, 246, 255), ForeColor = Color.FromArgb(29, 78, 216), Font = new Font("Segoe UI Semibold", 9f) };
                action.Click += (_, _) => onAction();
                heading.Click += (_, _) => onAction();
                detail.Click += (_, _) => onAction();
                Click += (_, _) => onAction();
                Controls.Add(action);
            }
            Paint += (_, e) => { using var border = new Pen(Color.FromArgb(203, 213, 225)); e.Graphics.DrawRectangle(border, 0, 0, Width - 1, Height - 1); };
            if (dismissAfterMs > 0)
            {
                var dismiss = new System.Windows.Forms.Timer { Interval = dismissAfterMs };
                dismiss.Tick += (_, _) => Close();
                FormClosed += (_, _) => dismiss.Dispose();
                Shown += (_, _) => dismiss.Start();
            }
        }

        protected override bool ShowWithoutActivation => true;

        protected override CreateParams CreateParams
        {
            get
            {
                var parameters = base.CreateParams;
                parameters.ExStyle |= 0x00000080 | 0x00000008 | 0x08000000;
                return parameters;
            }
        }
    }


    private static void Stop()
    {
        DiscardSavedReceive();
        watcher?.Stop();
        publisher?.Stop();
        activePeer?.Dispose();
        listener?.Dispose();
        listener = null;
        service = null;
        if (tray is not null) { tray.Visible = false; tray.Dispose(); }
        trayIcon?.Dispose();
    }
}
