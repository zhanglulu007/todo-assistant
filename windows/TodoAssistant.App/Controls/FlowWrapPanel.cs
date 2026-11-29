using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Windows.Foundation;

namespace TodoAssistant.App.Controls;

/// <summary>
/// Lightweight, rock-solid WinUI 3 wrapping panel that arranges child elements horizontally
/// and wraps to new rows when available width is exceeded.
/// </summary>
public sealed class FlowWrapPanel : Panel
{
    public static readonly DependencyProperty HorizontalSpacingProperty =
        DependencyProperty.Register(
            nameof(HorizontalSpacing),
            typeof(double),
            typeof(FlowWrapPanel),
            new PropertyMetadata(8.0, OnSpacingChanged));

    public static readonly DependencyProperty VerticalSpacingProperty =
        DependencyProperty.Register(
            nameof(VerticalSpacing),
            typeof(double),
            typeof(FlowWrapPanel),
            new PropertyMetadata(8.0, OnSpacingChanged));

    public double HorizontalSpacing
    {
        get => (double)GetValue(HorizontalSpacingProperty);
        set => SetValue(HorizontalSpacingProperty, value);
    }

    public double VerticalSpacing
    {
        get => (double)GetValue(VerticalSpacingProperty);
        set => SetValue(VerticalSpacingProperty, value);
    }

    private static void OnSpacingChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is FlowWrapPanel panel)
        {
            panel.InvalidateMeasure();
        }
    }

    protected override Size MeasureOverride(Size availableSize)
    {
        double maxWidth = double.IsInfinity(availableSize.Width) || availableSize.Width <= 0
            ? double.PositiveInfinity
            : availableSize.Width;

        double hSpace = Math.Max(0, HorizontalSpacing);
        double vSpace = Math.Max(0, VerticalSpacing);

        double lineWidth = 0;
        double lineHeight = 0;
        double totalWidth = 0;
        double totalHeight = 0;
        bool hasVisibleInLine = false;
        bool hasAnyLine = false;

        var childConstraint = new Size(maxWidth, double.PositiveInfinity);

        foreach (UIElement child in Children)
        {
            if (child.Visibility == Visibility.Collapsed)
            {
                continue;
            }

            child.Measure(childConstraint);
            Size desired = child.DesiredSize;

            double neededWidth = hasVisibleInLine ? lineWidth + hSpace + desired.Width : desired.Width;

            if (hasVisibleInLine && neededWidth > maxWidth)
            {
                totalWidth = Math.Max(totalWidth, lineWidth);
                totalHeight += (hasAnyLine ? vSpace : 0) + lineHeight;
                hasAnyLine = true;

                lineWidth = desired.Width;
                lineHeight = desired.Height;
            }
            else
            {
                lineWidth = neededWidth;
                lineHeight = Math.Max(lineHeight, desired.Height);
                hasVisibleInLine = true;
            }
        }

        if (hasVisibleInLine)
        {
            totalWidth = Math.Max(totalWidth, lineWidth);
            totalHeight += (hasAnyLine ? vSpace : 0) + lineHeight;
        }

        double finalWidth = double.IsInfinity(availableSize.Width)
            ? totalWidth
            : Math.Min(totalWidth, availableSize.Width);

        return new Size(Math.Max(0, finalWidth), Math.Max(0, totalHeight));
    }

    protected override Size ArrangeOverride(Size finalSize)
    {
        double maxWidth = finalSize.Width > 0 ? finalSize.Width : double.PositiveInfinity;
        double hSpace = Math.Max(0, HorizontalSpacing);
        double vSpace = Math.Max(0, VerticalSpacing);

        double x = 0;
        double y = 0;
        double lineHeight = 0;
        bool hasVisibleInLine = false;

        var currentRow = new List<(UIElement Child, Size Desired)>();

        void FlushRow()
        {
            if (currentRow.Count == 0)
            {
                return;
            }

            double curX = 0;
            foreach (var (child, desired) in currentRow)
            {
                double offsetY = Math.Max(0, (lineHeight - desired.Height) / 2.0);
                double width = Math.Min(desired.Width, Math.Max(0, maxWidth - curX));
                child.Arrange(new Rect(curX, y + offsetY, width, desired.Height));
                curX += desired.Width + hSpace;
            }

            y += lineHeight + vSpace;
            currentRow.Clear();
            x = 0;
            lineHeight = 0;
            hasVisibleInLine = false;
        }

        foreach (UIElement child in Children)
        {
            if (child.Visibility == Visibility.Collapsed)
            {
                child.Arrange(new Rect(0, 0, 0, 0));
                continue;
            }

            Size desired = child.DesiredSize;
            double neededX = hasVisibleInLine ? x + hSpace + desired.Width : desired.Width;

            if (hasVisibleInLine && neededX > maxWidth)
            {
                FlushRow();
            }

            currentRow.Add((child, desired));
            x = hasVisibleInLine ? x + hSpace + desired.Width : desired.Width;
            lineHeight = Math.Max(lineHeight, desired.Height);
            hasVisibleInLine = true;
        }

        FlushRow();
        return finalSize;
    }
}
