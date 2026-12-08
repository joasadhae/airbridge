using System.Security.Cryptography;
using System.Text;

namespace AirBridge.Windows;

internal static class PairingStore
{
    private static readonly string DirectoryPath = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "AirBridge");
    private static readonly string SecretPath = Path.Combine(DirectoryPath, "pairing.bin");
    private static readonly string PairedPath = Path.Combine(DirectoryPath, "paired");
    private static readonly byte[] Entropy = Encoding.UTF8.GetBytes("AirBridge pairing key v1");

    public static byte[] LoadOrCreateSecret()
    {
        Directory.CreateDirectory(DirectoryPath);
        if (File.Exists(SecretPath))
        {
            try
            {
                var storedSecret = ProtectedData.Unprotect(File.ReadAllBytes(SecretPath), Entropy, DataProtectionScope.CurrentUser);
                if ((IsPaired && storedSecret.Length == 32) || (!IsPaired && storedSecret.Length == 8 && storedSecret.All(value => value >= '0' && value <= '9'))) return storedSecret;
            }
            catch (CryptographicException) { File.Delete(SecretPath); if (File.Exists(PairedPath)) File.Delete(PairedPath); }
            File.Delete(SecretPath);
            if (File.Exists(PairedPath)) File.Delete(PairedPath);
        }
        else if (File.Exists(PairedPath)) File.Delete(PairedPath);
        var secret = Encoding.ASCII.GetBytes(RandomNumberGenerator.GetInt32(0, 100_000_000).ToString("D8"));
        File.WriteAllBytes(SecretPath, ProtectedData.Protect(secret, Entropy, DataProtectionScope.CurrentUser));
        return secret;
    }

    public static bool IsPaired => File.Exists(PairedPath);

    public static void MarkPaired(byte[] secret)
    {
        File.WriteAllBytes(SecretPath, ProtectedData.Protect(secret, Entropy, DataProtectionScope.CurrentUser));
        File.WriteAllText(PairedPath, "paired");
    }

    public static void Reset()
    {
        if (File.Exists(SecretPath)) File.Delete(SecretPath);
        if (File.Exists(PairedPath)) File.Delete(PairedPath);
    }
}
