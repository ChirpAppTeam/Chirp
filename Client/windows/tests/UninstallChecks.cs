namespace Chirp;

internal static class UninstallChecks
{
    internal static void Run()
    {
        var sandbox = Directory.CreateTempSubdirectory("Chirp-Uninstall-");
        try
        {
            var root = sandbox.CreateSubdirectory("RoomSecurityV1");
            var neighbor = Path.Combine(sandbox.CreateSubdirectory("V6").FullName, "identities.v6");
            File.WriteAllText(neighbor, "untouched");
            var export = Path.Combine(sandbox.FullName, "export.chirpkey");
            File.WriteAllText(export, "keep");
            foreach (var area in new[] { "ClientLogs", Path.Combine("Transfers", "partial") })
                File.WriteAllText(Path.Combine(root.CreateSubdirectory(area).FullName, "sample"), "test");
            File.WriteAllText(Path.Combine(root.FullName, "identities.room-security-v1"), "test");
            var lockPath = Path.Combine(root.FullName, "identity.lock");
            using var identity = new FileStream(lockPath, FileMode.CreateNew, FileAccess.ReadWrite, FileShare.None);
            UninstallData.RemoveContents(root.FullName, lockPath);
            UninstallData.RemoveContents(root.FullName, lockPath);
            if (root.EnumerateFileSystemInfos().Single().FullName != lockPath || File.ReadAllText(export) != "keep" ||
                File.ReadAllText(neighbor) != "untouched")
                throw new InvalidOperationException("Unexpected uninstall scope");
            Console.WriteLine("PASS private data removed while preserving the exclusive lock and external export");
        }
        finally { sandbox.Delete(recursive: true); }
    }
}
