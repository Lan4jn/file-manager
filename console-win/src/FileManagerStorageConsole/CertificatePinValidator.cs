using System;
using System.Linq;
using System.Net.Security;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;

namespace FileManagerStorageConsole
{
    public sealed class CertificateTrustPrompt
    {
        public string Subject { get; }
        public DateTime NotBefore { get; }
        public DateTime NotAfter { get; }
        public string Fingerprint { get; }
        public string PreviousFingerprint { get; }
        public bool IsChanged => PreviousFingerprint != null;

        internal CertificateTrustPrompt(X509Certificate2 cert, string fingerprint, string previousFingerprint)
        {
            Subject = cert.Subject;
            NotBefore = cert.NotBefore;
            NotAfter = cert.NotAfter;
            Fingerprint = fingerprint;
            PreviousFingerprint = previousFingerprint;
        }
    }

    public sealed class CertificatePinValidator
    {
        private const SslPolicyErrors PinnableErrors = SslPolicyErrors.RemoteCertificateChainErrors | SslPolicyErrors.RemoteCertificateNameMismatch;
        private readonly Func<CertificateTrustPrompt, bool> confirm;
        private readonly object gate = new object();
        private string trustedFingerprint;
        private string observedFingerprint;
        private bool promptInProgress;

        public CertificatePinValidator(string trustedFingerprint, Func<CertificateTrustPrompt, bool> confirm)
        {
            this.trustedFingerprint = NormalizeFingerprint(trustedFingerprint);
            this.confirm = confirm;
        }

        public string TrustedFingerprint { get { lock (gate) return trustedFingerprint; } }
        public string ObservedFingerprint { get { lock (gate) return observedFingerprint; } }

        public bool Validate(X509Certificate2 cert, SslPolicyErrors errors)
        {
            if (cert == null || (errors & SslPolicyErrors.RemoteCertificateNotAvailable) != 0) return false;

            string fingerprint = GetSha256(cert);
            DateTime now = DateTime.UtcNow;
            bool valid = cert.NotBefore.ToUniversalTime() <= now && now <= cert.NotAfter.ToUniversalTime();
            bool pinnable = (errors & ~PinnableErrors) == 0;

            string previous;
            lock (gate)
            {
                if (promptInProgress) return false;
                observedFingerprint = fingerprint;
                previous = trustedFingerprint;
                if (previous != null)
                {
                    if (string.Equals(previous, fingerprint, StringComparison.Ordinal)) return valid && pinnable;
                    // A changed pin is rejected even if Schannel trusts the new certificate.
                }
                else
                {
                    if (!valid || !pinnable) return false;
                    if (errors == SslPolicyErrors.None) return true;
                    // A first-use exception is only for a self-issued leaf intended for the Agent.
                    if (!cert.SubjectName.RawData.SequenceEqual(cert.IssuerName.RawData)) return false;
                }

                if (confirm == null) return false;
                promptInProgress = true;
            }

            try
            {
                // The UI callback can synchronously Invoke onto a thread that reads these properties.
                bool approved = confirm(new CertificateTrustPrompt(cert, fingerprint, previous));
                if (!approved || previous != null) return false;
                lock (gate) trustedFingerprint = fingerprint;
                return true;
            }
            finally
            {
                lock (gate) promptInProgress = false;
            }
        }

        public static string GetSha256(X509Certificate2 cert)
        {
            if (cert == null) throw new ArgumentNullException(nameof(cert));
            using (var sha256 = SHA256.Create())
                return BitConverter.ToString(sha256.ComputeHash(cert.RawData)).Replace('-', ':');
        }

        private static string NormalizeFingerprint(string value)
        {
            if (string.IsNullOrEmpty(value)) return null;
            string hex = value.Trim().Replace(":", string.Empty).Replace("-", string.Empty);
            // A malformed saved pin still fails closed; it must not be treated as no pin.
            if (hex.Length != 64 || !hex.All(Uri.IsHexDigit)) return value;
            return string.Join(":", Enumerable.Range(0, 32).Select(i => hex.Substring(i * 2, 2))).ToUpperInvariant();
        }
    }
}
