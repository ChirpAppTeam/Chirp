using System.Runtime.InteropServices;
using System.Security.Cryptography;
using Chirp;
using Windows.Security.Credentials.UI;

internal static class LoginResumptionChecks
{
    [DllImport("kernel32.dll")] private static extern nint GetConsoleWindow();

    public static void CheckKeyDeletion()
    {
        var sandbox = Path.Combine(Path.GetTempPath(), Guid.NewGuid().ToString("N"), "Windows");
        var storage = Path.Combine(sandbox, "RoomSecurityV1");
        var other = Path.Combine(sandbox, "V6");
        var provider = CngProvider.MicrosoftSoftwareKeyStorageProvider;
        var parameters = new CngKeyCreationParameters { Provider = provider };
        var name = WindowsHelloLoginKey.KeyName(storage);
        var otherName = WindowsHelloLoginKey.KeyName(other);
        if (name == otherName || !name.Contains("//Login-RoomSecurityV1-"))
            throw new Exception("Hello profile namespace drift");
        var target = new WindowsHelloLoginKey(storage);
        using (CngKey.Create(CngAlgorithm.Rsa, name, parameters)) { }
        try
        {
            using var neighbor = CngKey.Create(CngAlgorithm.Rsa, otherName, parameters);
            try
            {
                target.Delete(provider);
                target.Delete(provider);
                if (CngKey.Exists(name, provider) || !CngKey.Exists(otherName, provider))
                    throw new Exception("named key deletion affected the wrong installation");
            }
            finally { neighbor.Delete(); }
        }
        finally
        {
            if (CngKey.Exists(name, provider))
            {
                using var remaining = CngKey.Open(name, provider);
                remaining.Delete();
            }
        }
        Console.WriteLine("PASS CNG deleted only the named test key and accepted repeated cleanup");
    }

    // Use a unique container and public test data, independent of any installed Chirp login.
    public static async Task CheckProvider(bool interactive)
    {
        var availability = await UserConsentVerifier.CheckAvailabilityAsync();
        if (availability != UserConsentVerifierAvailability.Available)
        {
            Console.WriteLine($"SKIP Windows Hello provider ({availability})");
            return;
        }
        var key = new WindowsHelloLoginKey(Path.Combine(Path.GetTempPath(), Guid.NewGuid().ToString("N")));
        var owner = GetConsoleWindow();
        try
        {
            if (key.ExistingPublicKey() is not null || key.ExistingPublicKey() is not null)
                throw new Exception("first sign-in created a Windows Hello key");
            Console.WriteLine("PASS first sign-in checks a fresh container twice without enrollment or verification");
            if (!interactive) return;
            var enrolled = key.Enroll(owner);
            if (!enrolled.AsSpan().SequenceEqual(key.ExistingPublicKey()))
                throw new Exception("subsequent sign-in could not silently reuse the enrolled key");
            using var rsa = RSA.Create();
            rsa.ImportSubjectPublicKeyInfo(enrolled, out _);
            Console.WriteLine("PASS Windows Hello denied silent decryption of a freshly wrapped key");
            var value = RandomNumberGenerator.GetBytes(32);
            var wrapped = rsa.Encrypt(value, RSAEncryptionPadding.Pkcs1);
            for (var i = 0; i < 2; i++)
            {
                var result = key.Unlock(owner, "Unlock the Chirp test record", wrapped);
                if (!CryptographicOperations.FixedTimeEquals(value, result)) throw new Exception("wrong test data key");
                CryptographicOperations.ZeroMemory(result);
            }
            Console.WriteLine("PASS two interactive unlocks, with silent reads denied before and after each");
        }
        finally { key.Delete(); }
        if (key.ExistingPublicKey() is not null) throw new Exception("the cleared Hello key can still be opened");
        key.Delete();
        Console.WriteLine("PASS cleared Windows Hello key is absent and repeated cleanup succeeds");
    }
}
