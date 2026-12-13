namespace Chirp;

internal static class Program
{
    [STAThread]
    private static int Main(string[] args)
    {
        if (args is [var action, var storage] && action is "--uninstall-data" or "--uninstall-data-interactive")
        {
            // The uninstaller passes the same per-user data path as the UI.
            // Resolve the location independently and keep the store locked
            // until both the Passport key and all private data are gone.
            try
            {
                if (!Path.IsPathFullyQualified(storage) ||
                    !string.Equals(Path.GetFullPath(storage), DesktopStorage.Root, StringComparison.OrdinalIgnoreCase) ||
                    !Mutex.TryOpenExisting(@"Local\cn.youzifeile.Chirp.Desktop.Uninstalling", out var cleanup)) return 1;
                using var guard = cleanup;
                DesktopStorage.CheckPath(starting: false);
                var root = DesktopStorage.Root;
                var lockPath = Path.Combine(root, "identity.lock");
                using (var identity = Directory.Exists(root)
                    ? new FileStream(lockPath, FileMode.OpenOrCreate, FileAccess.ReadWrite, FileShare.None)
                    : null)
                {
                    new WindowsHelloLoginKey(root).Delete(action == "--uninstall-data-interactive" ? (nint)0 : null);
                    if (identity == null) return 0;
                    DesktopStorage.CheckPath(starting: false);
                    UninstallData.RemoveContents(root, lockPath);
                }
                File.Delete(lockPath);
                Directory.Delete(root);
                return 0;
            }
            catch (Exception e) { return e.HResult != 0 ? e.HResult : 1; }
        }

        using var running = new Mutex(false, @"Local\cn.youzifeile.Chirp.Desktop.Running");
        if (Mutex.TryOpenExisting(@"Local\cn.youzifeile.Chirp.Desktop.Uninstalling", out var uninstalling))
        {
            uninstalling.Dispose();
            return 1;
        }
        WinRT.ComWrappersSupport.InitializeComWrappers();
        Microsoft.UI.Xaml.Application.Start(_ =>
        {
            var queue = Microsoft.UI.Dispatching.DispatcherQueue.GetForCurrentThread();
            SynchronizationContext.SetSynchronizationContext(new Microsoft.UI.Dispatching.DispatcherQueueSynchronizationContext(queue));
            new App();
        });
        return 0;
    }
}
