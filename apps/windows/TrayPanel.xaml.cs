using W = System.Windows;
using M = System.Windows.Media;

namespace AirBridge.Windows;
public partial class TrayPanel : W.Controls.UserControl
{
    public TrayPanel(bool light)
    {
        InitializeComponent();
        if (!light) return;
        var colors = new Dictionary<string, string> {
            ["PanelLink"] = "#1D4ED8", ["PanelBackground"] = "#F8FAFC", ["PanelText"] = "#0F172A", ["PanelMuted"] = "#475569",
            ["PanelRaised"] = "#E2E8F0", ["PanelBorder"] = "#CBD5E1"
        };
        foreach (var (key, color) in colors) Resources[key] = (M.Brush)new M.BrushConverter().ConvertFromString(color)!;
    }
}
