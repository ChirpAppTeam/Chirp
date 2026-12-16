using System.Security.Cryptography;

namespace Chirp;

internal sealed class RegistrationBackup
{
    internal const string KeyExtension = ".chirpkey";
    private const int PasswordLength = 20;
    internal string Folder { get; }
    internal string KeyPath { get; }
    internal string PasswordPath { get; }

    internal RegistrationBackup(string folder, string nickname, DateTime date)
    {
        // Never fall back to the working directory if Windows can't resolve Documents.
        if (!Path.IsPathFullyQualified(folder) || !DesktopText.ValidName(nickname))
            throw new IOException("BACKUP_SAVE_FAILED");
        Folder = folder;
        // Apply the same Windows filename rules in portable tests on other platforms.
        const string invalid = "<>:\"/\\|?*";
        var safeName = new string(nickname.Select(c => invalid.Contains(c) ? '_' : c).ToArray());
        var basePath = Path.Combine(folder, FormattableString.Invariant($"Windows_{safeName}_{date:yyyyMMdd}"));
        // Keep each pair together even if only one file from an earlier backup remains.
        var stem = basePath;
        for (int copy = 2; Path.Exists(stem + KeyExtension) || Path.Exists(stem + ".txt"); copy++)
            stem = FormattableString.Invariant($"{basePath} ({copy})");
        KeyPath = stem + KeyExtension;
        PasswordPath = stem + ".txt";
    }

    internal static byte[] GeneratePassword() =>
        RandomNumberGenerator.GetItems("ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"u8, PasswordLength);

    internal async Task SaveAndVerify(byte[] key, byte[] password, Func<byte[], byte[], Task> verify)
    {
        if (key.Length is 0 or > 4096 || password.Length != PasswordLength)
            throw new IOException("BACKUP_NOT_CONFIRMED");

        var savedKey = new byte[key.Length];
        var savedPassword = new byte[password.Length];
        var rollback = new Stack<string>(2);
        bool verifying = false;
        try
        {
            // Hold both files exclusively until the engine has decrypted the saved copy.
            await using var keyFile = Create(KeyPath);
            rollback.Push(KeyPath);
            await using var passwordFile = Create(PasswordPath);
            rollback.Push(PasswordPath);
            await WriteAndRead(keyFile, key, savedKey);
            // Write only the ASCII password, with no BOM or trailing newline.
            await WriteAndRead(passwordFile, password, savedPassword);

            verifying = true;
            if (!CryptographicOperations.FixedTimeEquals(key, savedKey) ||
                !CryptographicOperations.FixedTimeEquals(password, savedPassword))
                throw new IOException("BACKUP_NOT_CONFIRMED");
            await verify(savedKey, savedPassword);
            rollback.Clear();
        }
        catch (Exception e) when (!verifying && e is IOException or UnauthorizedAccessException)
        {
            throw new IOException("BACKUP_SAVE_FAILED", e);
        }
        finally
        {
            CryptographicOperations.ZeroMemory(savedPassword);
            CryptographicOperations.ZeroMemory(savedKey);
            foreach (var path in rollback) Remove(path);
        }
    }

    private static FileStream Create(string path) =>
        new(path, FileMode.CreateNew, FileAccess.ReadWrite, FileShare.None, 1, FileOptions.Asynchronous | FileOptions.WriteThrough);

    private static async Task WriteAndRead(FileStream file, byte[] bytes, byte[] copy)
    {
        await file.WriteAsync(bytes);
        file.Position = 0;
        await file.ReadExactlyAsync(copy);
        if (file.Length != copy.Length) throw new IOException("BACKUP_SAVE_FAILED");
    }

    private static void Remove(string path)
    {
        try { File.Delete(path); }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException) { }
    }
}
