using Microsoft.UI.Input;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using TodoAssistant.Presentation;
using Windows.System;
using Windows.UI.Core;

namespace TodoAssistant.App.Controls;

/// <summary>
/// I-24 / F-31: Captures a Win32 hotkey combination (Ctrl/Alt/Shift + Key),
/// supports Esc to cancel and reset to default Alt+Shift+Space.
/// </summary>
public sealed partial class HotkeyRecorderBox : UserControl
{
    public static readonly DependencyProperty HotkeyTextProperty =
        DependencyProperty.Register(nameof(HotkeyText), typeof(string), typeof(HotkeyRecorderBox),
            new PropertyMetadata(HotkeySpec.Default.ToCanonicalString(), OnHotkeyTextChanged));

    public event EventHandler<HotkeySpec>? HotkeyRecorded;

    private bool _isRecording;

    public string HotkeyText
    {
        get => (string)GetValue(HotkeyTextProperty);
        set => SetValue(HotkeyTextProperty, value);
    }

    public HotkeyRecorderBox()
    {
        InitializeComponent();
        AutomationProperties.SetName(RecordButton, "录制全局速记快捷键");
        AutomationProperties.SetName(ResetButton, "恢复默认快捷键");
        Loaded += (_, _) => UpdateDisplay();
        ActualThemeChanged += (_, _) => UpdateDisplay();
    }

    private static void OnHotkeyTextChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is HotkeyRecorderBox box)
        {
            box.UpdateDisplay();
        }
    }

    private void UpdateDisplay()
    {
        if (_isRecording)
        {
            DisplayText.Text = "请按下组合键（Esc 取消）…";
            DisplayText.Foreground = ThemeResourceLookup.GetBrush(this, "AccentPrimaryBrush");
            RecordButton.BorderBrush = ThemeResourceLookup.GetBrush(this, "AccentPrimaryBrush");
            RecordIcon.Foreground = ThemeResourceLookup.GetBrush(this, "AccentPrimaryBrush");
            return;
        }

        string pretty = HotkeySpec.TryParse(HotkeyText, out HotkeySpec parsed)
            ? parsed.ToDisplayString()
            : HotkeySpec.Default.ToDisplayString();

        DisplayText.Text = pretty;
        DisplayText.Foreground = ThemeResourceLookup.GetBrush(this, "TextPrimaryBrush");
        RecordButton.ClearValue(BorderBrushProperty);
        RecordIcon.Foreground = ThemeResourceLookup.GetBrush(this, "TextSecondaryBrush");
        AutomationProperties.SetName(RecordButton, $"全局速记快捷键：{pretty}，点击重新录制");
    }

    private void RecordButton_Click(object sender, RoutedEventArgs e)
    {
        _isRecording = !_isRecording;
        UpdateDisplay();
        if (_isRecording)
        {
            RecordButton.Focus(FocusState.Programmatic);
        }
    }

    private void RecordButton_LostFocus(object sender, RoutedEventArgs e)
    {
        if (_isRecording)
        {
            _isRecording = false;
            UpdateDisplay();
        }
    }

    private void RecordButton_PreviewKeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (!_isRecording)
        {
            return;
        }

        e.Handled = true;

        if (e.Key == VirtualKey.Escape)
        {
            _isRecording = false;
            UpdateDisplay();
            return;
        }

        // Ignore bare modifier presses until a primary key is pressed.
        if (e.Key is VirtualKey.Control or VirtualKey.LeftControl or VirtualKey.RightControl
            or VirtualKey.Menu or VirtualKey.LeftMenu or VirtualKey.RightMenu
            or VirtualKey.Shift or VirtualKey.LeftShift or VirtualKey.RightShift
            or VirtualKey.LeftWindows or VirtualKey.RightWindows)
        {
            return;
        }

        bool ctrl = IsKeyDown(VirtualKey.Control);
        bool alt = IsKeyDown(VirtualKey.Menu);
        bool shift = IsKeyDown(VirtualKey.Shift);
        bool win = IsKeyDown(VirtualKey.LeftWindows) || IsKeyDown(VirtualKey.RightWindows);

        if (HotkeySpec.TryFromVirtualKey(ctrl, alt, shift, win, (uint)e.Key, out HotkeySpec spec))
        {
            _isRecording = false;
            HotkeyText = spec.ToCanonicalString();
            UpdateDisplay();
            HotkeyRecorded?.Invoke(this, spec);
        }
    }

    private void ResetButton_Click(object sender, RoutedEventArgs e)
    {
        _isRecording = false;
        HotkeyText = HotkeySpec.Default.ToCanonicalString();
        UpdateDisplay();
        HotkeyRecorded?.Invoke(this, HotkeySpec.Default);
    }

    private static bool IsKeyDown(VirtualKey key) =>
        (InputKeyboardSource.GetKeyStateForCurrentThread(key) & CoreVirtualKeyStates.Down) == CoreVirtualKeyStates.Down;
}
