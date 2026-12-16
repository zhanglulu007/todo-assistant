using System.Numerics;
using Microsoft.UI.Composition;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Hosting;
using Windows.UI.ViewManagement;

namespace TodoAssistant.App.Controls;

/// <summary>
/// Reusable Microsoft.UI.Composition motion helpers aligned with TodoAssistant's iOS Fluid Motion spec.
/// Respects the OS "Show animations in Windows" (UISettings.AnimationsEnabled) accessibility preference.
/// </summary>
public static class MotionHelper
{
    private static readonly UISettings SystemUiSettings = new();

    private static readonly DependencyProperty HoverScaleAttachedProperty =
        DependencyProperty.RegisterAttached(
            "HoverScaleAttached",
            typeof(bool),
            typeof(MotionHelper),
            new PropertyMetadata(false));

    public static bool AnimationsEnabled => SystemUiSettings.AnimationsEnabled;

    public static void AttachHoverScale(UIElement element, float hoverScale = 1.01f, float pressScale = 0.99f)
    {
        if ((bool)element.GetValue(HoverScaleAttachedProperty))
        {
            return;
        }

        element.SetValue(HoverScaleAttachedProperty, true);

        void UpdateCenterPoint()
        {
            if (element is FrameworkElement fe && fe.ActualWidth > 0 && fe.ActualHeight > 0)
            {
                Visual visual = ElementCompositionPreview.GetElementVisual(element);
                visual.CenterPoint = new Vector3((float)(fe.ActualWidth / 2.0), (float)(fe.ActualHeight / 2.0), 0f);
            }
        }

        void AnimateScale(float target)
        {
            if (!AnimationsEnabled)
            {
                return;
            }

            try
            {
                UpdateCenterPoint();
                Visual visual = ElementCompositionPreview.GetElementVisual(element);
                Compositor compositor = visual.Compositor;

                SpringVector3NaturalMotionAnimation spring = compositor.CreateSpringVector3Animation();
                spring.Target = "Scale";
                spring.FinalValue = new Vector3(target, target, 1f);
                spring.DampingRatio = 0.82f;
                spring.Period = TimeSpan.FromMilliseconds(160);
                visual.StartAnimation("Scale", spring);
            }
            catch
            {
                // Non-fatal if visual tree is tearing down.
            }
        }

        if (element is FrameworkElement frameworkElement)
        {
            frameworkElement.SizeChanged += (_, _) => UpdateCenterPoint();
        }

        element.PointerEntered += (_, _) => AnimateScale(hoverScale);
        element.PointerExited += (_, _) => AnimateScale(1f);
        element.PointerPressed += (_, _) => AnimateScale(pressScale);
        element.PointerReleased += (_, _) => AnimateScale(hoverScale);
        element.PointerCanceled += (_, _) => AnimateScale(1f);
        element.PointerCaptureLost += (_, _) => AnimateScale(1f);
    }

    public static void AnimateFadeSlideIn(UIElement element, double offsetY = 12, int durationMs = 240, int delayMs = 0)
    {
        if (!AnimationsEnabled)
        {
            return;
        }

        try
        {
            ElementCompositionPreview.SetIsTranslationEnabled(element, true);
            Visual visual = ElementCompositionPreview.GetElementVisual(element);
            Compositor compositor = visual.Compositor;

            CubicBezierEasingFunction ease = compositor.CreateCubicBezierEasingFunction(
                new Vector2(0.22f, 1.0f),
                new Vector2(0.36f, 1.0f));

            TimeSpan duration = TimeSpan.FromMilliseconds(Math.Max(60, durationMs));
            TimeSpan delay = TimeSpan.FromMilliseconds(Math.Max(0, delayMs));

            ScalarKeyFrameAnimation opacityAnim = compositor.CreateScalarKeyFrameAnimation();
            opacityAnim.InsertKeyFrame(0f, 0f);
            opacityAnim.InsertKeyFrame(1f, 1f, ease);
            opacityAnim.Duration = duration;
            opacityAnim.DelayTime = delay;

            Vector3KeyFrameAnimation translateAnim = compositor.CreateVector3KeyFrameAnimation();
            translateAnim.InsertKeyFrame(0f, new Vector3(0f, (float)offsetY, 0f));
            translateAnim.InsertKeyFrame(1f, Vector3.Zero, ease);
            translateAnim.Duration = duration;
            translateAnim.DelayTime = delay;

            visual.Opacity = 0f;
            visual.StartAnimation("Opacity", opacityAnim);
            visual.StartAnimation("Translation", translateAnim);
        }
        catch
        {
            // Keep UI responsive if composition visual isn't ready yet.
        }
    }

    public static void AnimateSlideInFromRight(UIElement element, double offsetX = 24, int durationMs = 260)
    {
        if (!AnimationsEnabled)
        {
            return;
        }

        try
        {
            ElementCompositionPreview.SetIsTranslationEnabled(element, true);
            Visual visual = ElementCompositionPreview.GetElementVisual(element);
            Compositor compositor = visual.Compositor;

            CubicBezierEasingFunction ease = compositor.CreateCubicBezierEasingFunction(
                new Vector2(0.22f, 1.0f),
                new Vector2(0.36f, 1.0f));

            TimeSpan duration = TimeSpan.FromMilliseconds(Math.Max(60, durationMs));

            ScalarKeyFrameAnimation opacityAnim = compositor.CreateScalarKeyFrameAnimation();
            opacityAnim.InsertKeyFrame(0f, 0f);
            opacityAnim.InsertKeyFrame(1f, 1f, ease);
            opacityAnim.Duration = duration;

            Vector3KeyFrameAnimation translateAnim = compositor.CreateVector3KeyFrameAnimation();
            translateAnim.InsertKeyFrame(0f, new Vector3((float)offsetX, 0f, 0f));
            translateAnim.InsertKeyFrame(1f, Vector3.Zero, ease);
            translateAnim.Duration = duration;

            visual.Opacity = 0f;
            visual.StartAnimation("Opacity", opacityAnim);
            visual.StartAnimation("Translation", translateAnim);
        }
        catch
        {
            // Non-fatal.
        }
    }

    public static void AnimateCheckBounce(UIElement element)
    {
        if (!AnimationsEnabled)
        {
            return;
        }

        try
        {
            if (element is FrameworkElement fe && fe.ActualWidth > 0 && fe.ActualHeight > 0)
            {
                Visual v = ElementCompositionPreview.GetElementVisual(element);
                v.CenterPoint = new Vector3((float)(fe.ActualWidth / 2.0), (float)(fe.ActualHeight / 2.0), 0f);
            }

            Visual visual = ElementCompositionPreview.GetElementVisual(element);
            Compositor compositor = visual.Compositor;
            SpringVector3NaturalMotionAnimation spring = compositor.CreateSpringVector3Animation();
            spring.Target = "Scale";
            spring.InitialValue = new Vector3(0.82f, 0.82f, 1f);
            spring.FinalValue = Vector3.One;
            spring.DampingRatio = 0.65f;
            spring.Period = TimeSpan.FromMilliseconds(190);
            visual.StartAnimation("Scale", spring);
        }
        catch
        {
            // Non-fatal.
        }
    }

    public static void StartBreathingOpacity(UIElement element, float minOpacity = 0.35f, int cycleMs = 1500)
    {
        if (!AnimationsEnabled)
        {
            return;
        }

        try
        {
            Visual visual = ElementCompositionPreview.GetElementVisual(element);
            Compositor compositor = visual.Compositor;

            ScalarKeyFrameAnimation anim = compositor.CreateScalarKeyFrameAnimation();
            anim.InsertKeyFrame(0f, 1f);
            anim.InsertKeyFrame(0.5f, Math.Clamp(minOpacity, 0.1f, 0.95f));
            anim.InsertKeyFrame(1f, 1f);
            anim.Duration = TimeSpan.FromMilliseconds(Math.Max(400, cycleMs));
            anim.IterationBehavior = AnimationIterationBehavior.Forever;
            visual.StartAnimation("Opacity", anim);
        }
        catch
        {
            // Non-fatal.
        }
    }

    public static void StopBreathingOpacity(UIElement element)
    {
        try
        {
            Visual visual = ElementCompositionPreview.GetElementVisual(element);
            visual.StopAnimation("Opacity");
            visual.Opacity = 1f;
        }
        catch
        {
            // Non-fatal.
        }
    }
}
