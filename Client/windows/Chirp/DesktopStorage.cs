using Microsoft.Win32;

namespace Chirp;

internal static class DesktopStorage
{
    // Keep the standalone installer's data root and Hello key name in sync.
    // Only non-sensitive UI preferences belong in this per-user registry key.
    private const string Preferences = @"HKEY_CURRENT_USER\Software\cn.youzifeile.Chirp\Windows\RoomSecurityV1";
    internal static string Root => Path.Combine(Environment.GetFolderPath(
        Environment.SpecialFolder.LocalApplicationData, Environment.SpecialFolderOption.DoNotVerify),
        "cn.youzifeile.Chirp", "Windows", "RoomSecurityV1");

    // Never open or delete the identity store through a redirected
    // application-owned folder. The Windows known folder can itself be moved.
    internal static void CheckPath(bool starting)
    {
        var root = Root;
        if (!Path.IsPathFullyQualified(root)) throw new IOException("IDENTITY_STORE_UNAVAILABLE");
        var windows = Path.GetDirectoryName(root)!;
        CheckItem(Path.GetDirectoryName(windows)!, true);
        CheckItem(windows, true);
        CheckItem(root, true);
        CheckItem(Path.Combine(root, "identity.lock"), false);
        if (!starting) return;
        CheckItem(Path.Combine(root, "identities.room-security-v1"), false);
        CheckItem(Path.Combine(root, "Transfers"), true);
        CheckItem(Path.Combine(root, "ClientLogs"), true);
        CheckItem(Path.Combine(root, "client-log.enabled"), false);
    }
    private static void CheckItem(string path, bool directory)
    {
        try
        {
            var attributes = File.GetAttributes(path);
            if (attributes.HasFlag(FileAttributes.ReparsePoint) ||
                attributes.HasFlag(FileAttributes.Directory) != directory)
                throw new IOException("IDENTITY_STORE_UNAVAILABLE");
        }
        catch (FileNotFoundException) { }
        catch (DirectoryNotFoundException) { }
    }

    private static object? GetValue(string key) => Registry.GetValue(Preferences, key, null);
    private static void PutValue(string key, int value) =>
        Registry.SetValue(Preferences, key, value, RegistryValueKind.DWord);

    private static readonly Dictionary<string, int> preferences = new();

    private static bool Unavailable(Exception error) => error is IOException or UnauthorizedAccessException
        or System.Security.SecurityException or System.Runtime.InteropServices.COMException;

    internal static int GetInt(string key, int fallback)
    {
        if (preferences.TryGetValue(key, out var cached)) return cached;
        try
        {
            if (GetValue(key) is int configured) return preferences[key] = configured;
        }
        catch (Exception e) when (Unavailable(e)) { }
        return fallback;
    }

    internal static void Set(string key, int value)
    {
        preferences[key] = value;
        try { PutValue(key, value); }
        catch (Exception e) when (Unavailable(e))
        {
            // A read-only profile must still let the user mute cues, change
            // theme and leave a call. This choice will last for this run.
            App.Page?.PreferencesUnavailable();
        }
    }
}
