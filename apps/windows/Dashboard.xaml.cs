using System.Windows.Media.Animation;
using W=System.Windows;
using M=System.Windows.Media;

namespace AirBridge.Windows;
public partial class Dashboard : W.Controls.UserControl
{
    public Dashboard()
    {
        InitializeComponent();
        ApplySystemTheme();
        for(int i=0;i<Nav.Children.Count;i++){
            int index=i;
            ((W.Controls.Button)Nav.Children[i]).Click+=(_,_)=>Navigate(index);
        }
        ToggleSidebar.Click += (_, _) => SetSidebarCollapsed(!sidebarCollapsed);
        SetSidebarCollapsed(false);
        ClipboardLayout.SizeChanged += (_, e) => ArrangeClipboard(e.NewSize.Width);
        ArrangeClipboard(0);
        DeviceLayout.SizeChanged += (_, e) => ArrangeDevice(e.NewSize.Width);
        ArrangeDevice(0);
        CancelReset.Click += (_, _) => CloseResetPrompt();
        ResetOverlay.PreviewKeyDown += (_, e) => { if (e.Key == W.Input.Key.Escape) { CloseResetPrompt(); e.Handled = true; } };
        Navigate(0);
    }
    public void ShowResetPrompt()
    {
        ResetOverlay.Visibility = W.Visibility.Visible;
        CancelReset.Focus();
    }
    public void CloseResetPrompt()
    {
        ResetOverlay.Visibility = W.Visibility.Collapsed;
        Reset.Focus();
    }
    private void ArrangeDevice(double width)
    {
        var wide = width >= 750;
        DeviceActionsColumn.Width = wide ? W.GridLength.Auto : new W.GridLength(0);
        W.Controls.Grid.SetColumn(DeviceActions, wide ? 1 : 0);
        W.Controls.Grid.SetRow(DeviceActions, wide ? 0 : 1);
        DeviceActions.Margin = wide ? new W.Thickness(16, 0, 0, 0) : new W.Thickness(0, 14, 0, 0);
    }
    private void ArrangeClipboard(double width)
    {
        var wide = width >= 700;
        ClipboardPreviewColumn.Width = wide ? new W.GridLength(1, W.GridUnitType.Star) : new W.GridLength(0);
        W.Controls.Grid.SetColumn(ClipboardPreviewCard, wide ? 1 : 0);
        W.Controls.Grid.SetRow(ClipboardPreviewCard, wide ? 0 : 1);
        ClipboardControlsCard.Margin = wide ? new W.Thickness(0, 0, 8, 16) : new W.Thickness(0, 0, 0, 16);
        ClipboardPreviewCard.Margin = wide ? new W.Thickness(8, 0, 0, 16) : new W.Thickness(0, 0, 0, 16);
    }
    private bool sidebarCollapsed;
    private int transferCount;
    public void SetTransferCount(int count)
    {
        transferCount = Math.Max(0, count);
        TransferBadgeText.Text = transferCount > 99 ? "99+" : transferCount.ToString();
        TransferBadge.Visibility = !sidebarCollapsed && transferCount > 0 ? W.Visibility.Visible : W.Visibility.Collapsed;
    }
    private void SetSidebarCollapsed(bool collapsed)
    {
        sidebarCollapsed = collapsed;
        SetTransferCount(transferCount);
        SidebarColumn.Width = new W.GridLength(collapsed ? 72 : 218);
        Sidebar.Padding = collapsed ? new W.Thickness(12, 27, 11, 24) : new W.Thickness(17, 27, 9, 24);
        NetworkCard.Visibility = collapsed ? W.Visibility.Collapsed : W.Visibility.Visible;
        ToggleSidebar.ToolTip = collapsed ? "Expand sidebar" : "Collapse sidebar";
        W.Automation.AutomationProperties.SetName(ToggleSidebar, (string)ToggleSidebar.ToolTip);
        foreach (W.Controls.Button button in Nav.Children)
        {
            var content = (W.Controls.StackPanel)button.Content;
            var icon = (W.Controls.TextBlock)content.Children[0];
            var label = (W.Controls.TextBlock)content.Children[1];
            button.ToolTip = label.Text;
            W.Automation.AutomationProperties.SetName(button, label.Text);
            label.Visibility = collapsed ? W.Visibility.Collapsed : W.Visibility.Visible;
            icon.Margin = collapsed ? new W.Thickness(0) : new W.Thickness(0, 0, 12, 0);
            button.Padding = collapsed ? new W.Thickness(0, 11, 0, 11) : new W.Thickness(16, 11, 16, 11);
            button.Margin = collapsed ? new W.Thickness(0, 4, 0, 4) : new W.Thickness(0, 4, 8, 4);
            button.HorizontalContentAlignment = collapsed ? W.HorizontalAlignment.Center : W.HorizontalAlignment.Left;
        }
    }
    void ApplySystemTheme()
    {
        var light = Microsoft.Win32.Registry.GetValue(
            @"HKEY_CURRENT_USER\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize",
            "AppsUseLightTheme", 0) is int value && value != 0;
        if (!light) return;
        var colors = new Dictionary<string, string>
        {
            ["ThemeBackground"] = "#F1F5F9", ["ThemeSidebar"] = "#F8FAFC",
            ["ThemeCard"] = "#FFFFFF", ["ThemeElevated"] = "#F1F5F9",
            ["ThemeBorder"] = "#CBD5E1", ["ThemeText"] = "#0F172A",
            ["ThemeMuted"] = "#475569", ["ThemeButton"] = "#E2E8F0",
            ["ThemeNavSelected"] = "#DBEAFE", ["ThemeNavSelectedText"] = "#2563EB",
            ["ThemeNavText"] = "#475569", ["ThemeSuccess"] = "#047857", ["ThemeDropHover"] = "#DBEAFE"
        };
        foreach (var (name, color) in colors)
            Resources[name] = (M.Brush)new M.BrushConverter().ConvertFromString(color)!;
    }
    private bool dropHover;
    public void SetDropHover(bool active)
    {
        if (dropHover == active) return;
        dropHover = active;
        DropSurface.Background = (M.Brush)Resources[active ? "ThemeDropHover" : "ThemeCard"];
        DropOutline.Stroke = active ? (M.Brush)new M.BrushConverter().ConvertFromString("#3B82F6")! : (M.Brush)Resources["ThemeBorder"];
        DropTitle.Text = active ? "Release to send files" : "Drop files here to send";
    }
    public int CurrentPage { get; private set; }
    public event Action? PageChanged;
    public void OpenClipboardPage() => Navigate(2);
    public void OpenTransfersPage() => Navigate(1);
    public void OpenPairingPage() => Navigate(3);
    void Navigate(int index)
    {
        Title.Text = new[] { "Dashboard", "Transfers & queue", "Clipboard", "Devices & pairing", "Settings" }[index];
        Title.Visibility = index == 1 ? W.Visibility.Visible : W.Visibility.Collapsed;
        for(int i=0;i<Pages.Children.Count;i++){
            Pages.Children[i].Visibility=i==index?W.Visibility.Visible:W.Visibility.Collapsed;
            var button = (W.Controls.Button)Nav.Children[i];
            button.Background = i == index ? (M.Brush)Resources["ThemeNavSelected"] : M.Brushes.Transparent;
            button.Foreground = (M.Brush)Resources[i == index ? "ThemeNavSelectedText" : "ThemeNavText"];
        }
        CurrentPage = index;
        PageChanged?.Invoke();
        Scroll.ScrollToTop();
        if(!W.SystemParameters.ClientAreaAnimation)return;
        var slide=new M.TranslateTransform();
        Pages.RenderTransform=slide;
        var duration=new W.Duration(TimeSpan.FromMilliseconds(190));
        slide.BeginAnimation(M.TranslateTransform.YProperty,new DoubleAnimation(10,0,duration){EasingFunction=new CubicEase{EasingMode=EasingMode.EaseOut}});
        Pages.BeginAnimation(OpacityProperty,new DoubleAnimation(.5,1,duration));
    }
}
