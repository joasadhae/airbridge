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
        Navigate(0);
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
            ["ThemeNavText"] = "#475569"
        };
        foreach (var (name, color) in colors)
            Resources[name] = (M.Brush)new M.BrushConverter().ConvertFromString(color)!;
    }
    public void OpenClipboardPage() => Navigate(2);
    void Navigate(int index)
    {
        Title.Text=new[]{"Overview","Transfers","Clipboard","Devices & pairing","Settings"}[index];
        for(int i=0;i<Pages.Children.Count;i++){
            Pages.Children[i].Visibility=i==index?W.Visibility.Visible:W.Visibility.Collapsed;
            var button = (W.Controls.Button)Nav.Children[i];
            button.Background = i == index ? (M.Brush)Resources["ThemeNavSelected"] : M.Brushes.Transparent;
            button.Foreground = (M.Brush)Resources[i == index ? "ThemeNavSelectedText" : "ThemeNavText"];
        }
        Scroll.ScrollToTop();
        if(!W.SystemParameters.ClientAreaAnimation)return;
        var slide=new M.TranslateTransform();
        Pages.RenderTransform=slide;
        var duration=new W.Duration(TimeSpan.FromMilliseconds(190));
        slide.BeginAnimation(M.TranslateTransform.YProperty,new DoubleAnimation(10,0,duration){EasingFunction=new CubicEase{EasingMode=EasingMode.EaseOut}});
        Pages.BeginAnimation(OpacityProperty,new DoubleAnimation(.5,1,duration));
    }
}
