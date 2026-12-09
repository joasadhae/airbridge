using System.Windows.Media.Animation;
using W=System.Windows;
using M=System.Windows.Media;

namespace AirBridge.Windows;
public partial class Dashboard : W.Controls.UserControl
{
    public Dashboard()
    {
        InitializeComponent();
        for(int i=0;i<Nav.Children.Count;i++){
            int index=i;
            ((W.Controls.Button)Nav.Children[i]).Click+=(_,_)=>Navigate(index);
        }
        Navigate(0);
    }
    public void OpenClipboardPage() => Navigate(2);
    void Navigate(int index)
    {
        Title.Text=new[]{"Overview","Transfers","Clipboard","Devices & pairing","Settings"}[index];
        for(int i=0;i<Pages.Children.Count;i++){
            Pages.Children[i].Visibility=i==index?W.Visibility.Visible:W.Visibility.Collapsed;
            var button = (W.Controls.Button)Nav.Children[i];
            button.Background = i == index ? new M.SolidColorBrush(M.Color.FromRgb(21, 34, 60)) : M.Brushes.Transparent;
            button.Foreground = i == index ? new M.SolidColorBrush(M.Color.FromRgb(96, 165, 250)) : new M.SolidColorBrush(M.Color.FromRgb(148, 163, 184));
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
