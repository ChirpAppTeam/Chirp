using System.Runtime.InteropServices;
using Microsoft.UI.Dispatching;
using Microsoft.UI.Xaml;
using Microsoft.Windows.AppLifecycle;
using Windows.ApplicationModel.Activation;

namespace Chirp;

public partial class App : Application
{
    [DllImport("user32.dll")] private static extern bool AllowSetForegroundWindow(uint processId);

    private static MainWindow? window;
    internal static MainPage? Page => window?.Page;
    internal static readonly AudioService Audio = new();
    internal static ProtocolClient? Protocol { get; set; }
    internal static bool Exiting { get; private set; }
    private AppInstance? instance;
    private readonly Queue<AppActivationArguments> pending = new();
    public App() => InitializeComponent();

    protected override async void OnLaunched(Microsoft.UI.Xaml.LaunchActivatedEventArgs args)
    {
        var dispatcher = DispatcherQueue.GetForCurrentThread();
        instance = AppInstance.GetCurrent();
        var activation = instance.GetActivatedEventArgs();
        // Subscribe before publishing the key so a second launch during startup is delivered.
        instance.Activated += (_, next) => dispatcher.TryEnqueue(() => Activate(next));
        var target = AppInstance.FindOrRegisterForKey("Chirp.RoomSecurityV1");
        if (!target.IsCurrent)
        {
            AllowSetForegroundWindow(target.ProcessId);
            try { await target.RedirectActivationToAsync(activation); }
            catch (Exception e) when (e is COMException or InvalidOperationException or OperationCanceledException)
            {
                // A closing primary can disappear while the redirect is in flight.
                // A secondary must never start another identity writer.
                Environment.ExitCode = 1;
            }
            finally { Exit(); }
            return;
        }
        window ??= new MainWindow();
        Activate(activation);
        while (pending.TryDequeue(out var next)) Activate(next);
    }

    private void Activate(AppActivationArguments args)
    {
        if (Exiting) return;
        if (window is null)
        {
            pending.Enqueue(args);
            return;
        }
        window.BringToFront();
        if (args.Kind == ExtendedActivationKind.Protocol) window.Page.DisarmLaunch();
        if (args.Data is not IProtocolActivatedEventArgs protocol) return;
        try
        {
            if (DesktopText.ActivationLink(protocol.Uri?.OriginalString) is { } link)
                window.Page.HandleCallback(link);
        }
        catch (Exception e) when (e is UriFormatException or ArgumentException or COMException)
        {
            // An invalid external URL should not terminate the active call.
        }
    }

    internal static async Task Quit()
    {
        if (Exiting || window is not { } main) return;
        Exiting = true;
        MainPage.InterruptUnlock();
        try
        {
            main.Page.Detach();
            var routesStopped = main.Page.StopAudioRoutesAsync();
            await main.Page.Shutdown();
            if (Protocol is not null) await Protocol.DisposeAsync();
            await routesStopped;
        }
        finally
        {
            main.CloseAfterShutdown();
            window = null;
            Current.Exit();
        }
    }
}
