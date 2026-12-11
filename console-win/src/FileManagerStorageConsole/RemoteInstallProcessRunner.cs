using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.Diagnostics;
using System.Linq;
using System.Runtime.InteropServices;
using Microsoft.Win32.SafeHandles;
using System.Text;
using System.Threading;
using System.Threading.Tasks;

namespace FileManagerStorageConsole
{
    internal interface IRemoteInstallRunner
    {
        Task<RemoteInstallProcessResult> RunAsync(string file, IReadOnlyList<string> args, Action<string, bool> onLine, CancellationToken cancellationToken);
    }

    internal sealed class RemoteInstallProcessResult
    {
        internal RemoteInstallProcessResult(int exitCode, string stdout) { ExitCode = exitCode; Stdout = stdout; }
        internal int ExitCode { get; }
        internal string Stdout { get; }
    }

    internal sealed class RemoteInstallProcessRunner : IRemoteInstallRunner
    {
        private const int StdoutLimit = 65536;

        public Task<RemoteInstallProcessResult> RunAsync(string file, IReadOnlyList<string> args, Action<string, bool> onLine, CancellationToken cancellationToken) =>
            Task.Run(() => Run(file, args, onLine, cancellationToken), cancellationToken);

        private static RemoteInstallProcessResult Run(string file, IReadOnlyList<string> args, Action<string, bool> onLine, CancellationToken cancellationToken)
        {
            cancellationToken.ThrowIfCancellationRequested();
            var start = new ProcessStartInfo(file, string.Join(" ", args.Select(QuoteWindowsArgument)))
            {
                UseShellExecute = false, CreateNoWindow = true,
                RedirectStandardInput = true, RedirectStandardOutput = true, RedirectStandardError = true,
                StandardOutputEncoding = Encoding.UTF8, StandardErrorEncoding = Encoding.UTF8
            };
            using (var process = new Process { StartInfo = start })
            {
                var stdout = new StringBuilder();
                var stdoutClosed = new TaskCompletionSource<bool>();
                var stderrClosed = new TaskCompletionSource<bool>();
                bool overflow = false;
                process.OutputDataReceived += (_, evt) =>
                {
                    if (evt.Data == null) { stdoutClosed.TrySetResult(true); return; }
                    if (overflow || cancellationToken.IsCancellationRequested) return;
                    if (evt.Data.Length >= StdoutLimit - stdout.Length)
                    {
                        overflow = true;
                        stdout.Clear();
                    }
                    else stdout.Append(evt.Data).Append('\n');
                };
                process.ErrorDataReceived += (_, evt) =>
                {
                    if (evt.Data == null) stderrClosed.TrySetResult(true);
                    else if (!cancellationToken.IsCancellationRequested) onLine?.Invoke(evt.Data, true);
                };
                try { process.Start(); }
                catch (Win32Exception) { throw new InvalidOperationException("无法启动 OpenSSH 客户端，请确认 ssh.exe 和 scp.exe 的路径及系统兼容性。"); }
                using (var job = ProcessJob.TryAttach(process))
                {
                    bool readingOut = false, readingErr = false;
                    try
                    {
                        process.StandardInput.Close();
                        process.BeginOutputReadLine();
                        readingOut = true;
                        process.BeginErrorReadLine();
                        readingErr = true;
                        // WaitForExit() (no timeout) also waits for stream EOF and can hang if a child holds a pipe.
                        while (!process.WaitForExit(100)) cancellationToken.ThrowIfCancellationRequested();
                        cancellationToken.ThrowIfCancellationRequested();
                        job?.Dispose(); // Kill only descendants assigned to this invocation's Job Object.
                        if (!Task.WhenAll(stdoutClosed.Task, stderrClosed.Task).Wait(2000, cancellationToken))
                            throw new InvalidOperationException("SSH 已退出，但输出管道未在限时内关闭；未使用不完整的安装结果。");
                        cancellationToken.ThrowIfCancellationRequested();
                        if (overflow) throw new InvalidOperationException("远端输出超出安全限制；已丢弃结果以保护凭据。");
                        return new RemoteInstallProcessResult(process.ExitCode, stdout.ToString());
                    }
                    finally
                    {
                        if (readingOut) process.CancelOutputRead();
                        if (readingErr) process.CancelErrorRead();
                        job?.Dispose();
                        // Assignment can fail under a preexisting non-nestable Windows 7 job; still stop our root without waiting for EOF.
                        try { if (!process.HasExited) process.Kill(); }
                        catch (InvalidOperationException) { }
                        catch (Win32Exception) { }
                    }
                }
            }
        }

        private static class ProcessJob
        {
            private const int ExtendedLimitInformation = 9;
            private const uint KillOnClose = 0x2000;

            internal static SafeFileHandle TryAttach(Process process)
            {
                var job = CreateJobObject(IntPtr.Zero, null);
                if (job.IsInvalid) { job.Dispose(); return null; }
                bool keep = false;
                try
                {
                    var limits = new ExtendedLimits();
                    limits.Basic.Flags = KillOnClose;
                    if (!SetInformationJobObject(job, ExtendedLimitInformation, ref limits, (uint)Marshal.SizeOf(typeof(ExtendedLimits))) ||
                        !AssignProcessToJobObject(job, process.Handle)) return null;
                    keep = true;
                    return job;
                }
                catch (InvalidOperationException) { return null; }
                catch (Win32Exception) { return null; }
                finally { if (!keep) job.Dispose(); }
            }

            [StructLayout(LayoutKind.Sequential)]
            private struct BasicLimits
            {
                internal long ProcessTime, JobTime;
                internal uint Flags;
                internal UIntPtr MinimumWorkingSet, MaximumWorkingSet;
                internal uint ActiveProcessLimit;
                internal UIntPtr Affinity;
                internal uint PriorityClass, SchedulingClass;
            }

            [StructLayout(LayoutKind.Sequential)]
            private struct IoCounters
            {
                internal ulong ReadOperations, WriteOperations, OtherOperations, ReadBytes, WriteBytes, OtherBytes;
            }

            [StructLayout(LayoutKind.Sequential)]
            private struct ExtendedLimits
            {
                internal BasicLimits Basic;
                internal IoCounters Io;
                internal UIntPtr ProcessMemory, JobMemory, PeakProcessMemory, PeakJobMemory;
            }

            [DllImport("kernel32.dll", CharSet = CharSet.Unicode)]
            private static extern SafeFileHandle CreateJobObject(IntPtr attributes, string name);
            [DllImport("kernel32.dll")]
            [return: MarshalAs(UnmanagedType.Bool)]
            private static extern bool SetInformationJobObject(SafeFileHandle job, int infoClass, ref ExtendedLimits limits, uint length);
            [DllImport("kernel32.dll")]
            [return: MarshalAs(UnmanagedType.Bool)]
            private static extern bool AssignProcessToJobObject(SafeFileHandle job, IntPtr process);
        }

        // The .NET Framework does not have ProcessStartInfo.ArgumentList. These are Windows argv escapes,
        // not shell escapes: the POSIX command is encoded as a single argument passed to ssh.exe.
        internal static string QuoteWindowsArgument(string value)
        {
            var result = new StringBuilder("\"");
            int slashes = 0;
            foreach (char c in value)
            {
                if (c == '\\') { slashes++; continue; }
                result.Append('\\', c == '"' ? slashes * 2 + 1 : slashes).Append(c);
                slashes = 0;
            }
            return result.Append('\\', slashes * 2).Append('"').ToString();
        }
    }
}
