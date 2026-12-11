using System;
using System.Net;
using System.Security.Authentication;

namespace FileManagerStorageConsole
{
    public static class TlsBootstrap
    {
        // Schannel's TLS 1.3 flag; not every net48 reference assembly names it.
        private const SslProtocols Tls13 = (SslProtocols)12288;
        private static SslProtocols protocols = PreferredProtocols();

        // HttpClientHandler has its own SSL protocol setting in .NET Framework 4.8.
        internal static SslProtocols Protocols => protocols;

        public static void Configure()
        {
            try
            {
                ServicePointManager.SecurityProtocol = (SecurityProtocolType)protocols;
            }
            catch (NotSupportedException) when ((protocols & Tls13) != 0)
            {
                ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12;
                protocols = SslProtocols.Tls12;
            }
        }

        private static SslProtocols PreferredProtocols()
        {
            // With the app manifest, Environment.OSVersion reports the actual Windows build.
            // Schannel supports TLS 1.3 starting with Server 2022 (20348) and Windows 11 (22000),
            // not Windows 10 or 7/8/8.1. The mask cannot override Windows security policy.
            Version windows = Environment.OSVersion.Version;
            return windows >= new Version(10, 0, 20348) ? SslProtocols.Tls12 | Tls13 : SslProtocols.Tls12;
        }
    }
}
