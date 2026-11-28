using Microsoft.UI.Dispatching;
using Microsoft.UI.Xaml;
using Microsoft.Windows.AppLifecycle;

namespace TodoAssistant.App;

public static class Program
{
    internal static bool StartInBackground { get; private set; }
    internal static AppActivationArguments? InitialActivationArgs { get; private set; }
    internal static string[] CommandLineArgs { get; private set; } = [];

    [STAThread]
    private static int Main(string[] args)
    {
        CommandLineArgs = args;
        StartInBackground = args.Any(a =>
            string.Equals(a, "--background", StringComparison.OrdinalIgnoreCase) ||
            string.Equals(a, "/background", StringComparison.OrdinalIgnoreCase));

        WinRT.ComWrappersSupport.InitializeComWrappers();

        AppActivationArguments activatedArgs = AppInstance.GetCurrent().GetActivatedEventArgs();
        InitialActivationArgs = activatedArgs;

        AppInstance mainInstance = AppInstance.FindOrRegisterForKey("TodoAssistant.MainInstance");
        if (!mainInstance.IsCurrent)
        {
            // Redirect activation on a non-STA thread so the calling thread cannot deadlock.
            try
            {
                Task.Run(async () => await mainInstance.RedirectActivationToAsync(activatedArgs).AsTask())
                    .GetAwaiter()
                    .GetResult();
            }
            catch
            {
                // Best effort if the primary instance is shutting down.
            }

            return 0;
        }

        mainInstance.Activated += OnMainInstanceActivated;

        Application.Start(p =>
        {
            var context = new DispatcherQueueSynchronizationContext(DispatcherQueue.GetForCurrentThread());
            SynchronizationContext.SetSynchronizationContext(context);
            _ = new App();
        });

        return 0;
    }

    private static void OnMainInstanceActivated(object? sender, AppActivationArguments e)
    {
        App.HandleRedirectedActivation(e);
    }
}
