namespace Chirp;

internal static class UninstallData
{
    // The caller owns identity.lock. Never traverse a junction or a link to
    // another folder. Delete only inside the independently checked data root.
    internal static void RemoveContents(string root, string lockPath)
    {
        var directory = new DirectoryInfo(root);
        if ((directory.Attributes & FileAttributes.ReparsePoint) != 0)
            throw new IOException("IDENTITY_STORE_UNAVAILABLE");
        foreach (var entry in directory.EnumerateFileSystemInfos())
        {
            if (string.Equals(entry.FullName, lockPath, StringComparison.OrdinalIgnoreCase)) continue;
            if (entry is DirectoryInfo child && (entry.Attributes & FileAttributes.ReparsePoint) == 0)
                RemoveContents(child.FullName, lockPath);
            entry.Delete();
        }
    }
}
