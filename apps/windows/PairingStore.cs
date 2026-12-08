using System.Security.Cryptography;
using System.Text;

namespace AirBridge.Windows;

internal static class PairingStore
{
    private static readonly string DirectoryPath = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "AirBridge");
    private static readonly string SecretPath = Path.Combine(DirectoryPath, "pairing.bin");
    private static readonly string PairedPath = Path.Combine(DirectoryPath, "paired");
    private static readonly byte[] Entropy = Encoding.UTF8.GetBytes("AirBridge pairing key v1");

    public static byte[]? LoadPairedKey()
    {
        if (!File.Exists(SecretPath) || !File.Exists(PairedPath)) return null;
        try
        {
            var key = ProtectedData.Unprotect(File.ReadAllBytes(SecretPath), Entropy, DataProtectionScope.CurrentUser);
            return key.Length == 32 ? key : null;
        }
        catch (CryptographicException) { return null; }
    }
    public static void MarkPaired(byte[] secret)
    {
        Directory.CreateDirectory(DirectoryPath);
        File.WriteAllBytes(SecretPath, ProtectedData.Protect(secret, Entropy, DataProtectionScope.CurrentUser));
        File.WriteAllText(PairedPath, "paired");
    }

    public static void Reset()
    {
        if (File.Exists(SecretPath)) File.Delete(SecretPath);
        if (File.Exists(PairedPath)) File.Delete(PairedPath);
    }
}
