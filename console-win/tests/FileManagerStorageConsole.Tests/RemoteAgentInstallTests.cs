using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;

namespace FileManagerStorageConsole.Tests
{
    internal static class RemoteAgentInstallTests
    {
        private const string Temp = "/tmp/fm-agent-install.aB123z";
        private const string Admin = "abcdefghijklmnopqrstuvwxyzADMIN123456";
        private const string Data = "abcdefghijklmnopqrstuvwxyzDATA1234567";
        private const string Result = "FM_AGENT_INSTALL_RESULT={\"ok\":true,\"action\":\"install\",\"mode\":\"data\",\"endpoint\":\"http://agent.example:19091\",\"adminToken\":\"" + Admin + "\",\"dataToken\":\"" + Data + "\",\"tlsEnabled\":false,\"certSha256\":\"\",\"version\":\"2.0-beta-build162\",\"installDir\":\"/opt/file-manager-agent\",\"rootDir\":\"/srv/file-manager/agent-storage\",\"serviceName\":\"file-manager-agent\"}";

        internal static void Run(Action<string, Action> test)
        {
            test("远程安装：POSIX 转义和手动命令", Manual);
            test("远程安装：严格解析模式、结果和凭据", Parse);
            test("远程安装：严格验证 SSH 目标和临时目录", Validate);
            test("远程安装：Fake 安装和安全日志", Success);
            test("远程安装：SCP 使用配套 SSH 或兼容的覆写路径", ScpCommand);
            test("远程安装：本地进程派生继承管道时取消有界", BoundedCancellation);
            test("远程安装：Fake 失败和取消清理", Cleanup);
        }

        private static RemoteAgentInstallOptions Options() => new RemoteAgentInstallOptions
        {
            SshTarget = "ops@agent.example", SshPort = 2222, Sudo = true,
            JarUrl = "https://mirror.example/agent.jar", RootDirectory = "/srv/O'Brien $(touch bad)"
        };

        private static void Manual()
        {
            Check(RemoteAgentInstaller.QuotePosix("") == "''" && RemoteAgentInstaller.QuotePosix("a'b $HOME;*中文") == "'a'\"'\"'b $HOME;*中文'", "POSIX 引用不正确");
            var options = Options();
            options.ScriptUrl = "https://mirror.example/install-agent.sh?c='a'";
            var commands = RemoteAgentInstaller.BuildManualCommands(options);
            const string pipeline = "curl -q -fsSL --proto '=https' --proto-redir '=https' -- 'https://mirror.example/install-agent.sh?c='\"'\"'a'\"'\"'' | sudo bash -s -- --mode 'data' --url 'https://mirror.example/agent.jar' --port '19091' --root-dir '/srv/O'\"'\"'Brien $(touch bad)'";
            Check(commands.Online == "bash -o pipefail -c " + RemoteAgentInstaller.QuotePosix(pipeline), "在线管道没有显式 Bash pipefail、限制 HTTPS 重定向或安全保留参数");
            Check(commands.Offline.StartsWith("sudo bash './install-agent.sh'", StringComparison.Ordinal), "离线命令未调用本地脚本");
            options.ScriptUrl = "http://mirror.example/install-agent.sh";
            Throws<ArgumentException>(() => RemoteAgentInstaller.BuildManualCommands(options));
            options.ScriptUrl = null;
            options.JarUrl = null;
            options.LocalJarPath = @"C:\Test Space\agent.jar";
            commands = RemoteAgentInstaller.BuildManualCommands(options);
            Check(commands.Offline.Contains("--jar './file-manager-agent-2.0-beta-build162.jar'") && !commands.Offline.Contains(@"C:\"), "手动命令包含 Windows 路径");
        }

        private static void Parse()
        {
            var data = RemoteAgentInstaller.ParseResult("login message\r\n" + Result + "\r\n", "data");
            Check(data.Endpoint == "http://agent.example:19091" && data.DataToken == Data && data.AdminToken == null && data.CertSha256 == null, "数据安装不得返回管理凭据供 UI 回填");
            var controlLine = Result.Replace("\"mode\":\"data\"", "\"mode\":\"control\"").Replace(Data, "").Replace("http://agent.example", "http://127.0.0.1").Replace("/srv/file-manager/agent-storage", "");
            var control = RemoteAgentInstaller.ParseResult(controlLine, "control");
            Check(control.AdminToken == Admin && control.DataToken == null, "控制安装凭据错误");
            string compactPin = new string('a', 64);
            var tls = RemoteAgentInstaller.ParseResult(Result.Replace("http:", "https:").Replace("\"tlsEnabled\":false", "\"tlsEnabled\":true")
                .Replace("\"certSha256\":\"\"", "\"certSha256\":\"" + compactPin + "\""), "data");
            Check(tls.CertSha256 == string.Join(":", Enumerable.Repeat("AA", 32)), "未把脚本的连续十六进制指纹转换成数据源规范格式");
            foreach (string invalid in new[] { "  " + Result, Result + "\n" + Result,
                Result.Replace("true", "\"true\""), Result.Replace("\"ok\":true", "\"ok\":false,\"ok\":true"),
                Result.Replace("\"ok\":true", "'ok':true"), Result.Insert(Result.Length - 1, ","),
                Result.Replace("http://agent.example:19091", "http://user@agent.example:19091"),
                Result.Replace("http://agent.example:19091", " http://agent.example:19091"),
                Result.Replace("agent.example", Data + ".example"), Result.Replace(Data, Admin), Result.Replace(Data, ""), Result + "junk" })
                Throws<FormatException>(() => RemoteAgentInstaller.ParseResult(invalid, "data"));
            Throws<FormatException>(() => RemoteAgentInstaller.ParseResult(Result, "control"));
            foreach (string prefix in new[] { "env:", "file:", "enc:" })
                Throws<FormatException>(() => RemoteAgentInstaller.ParseResult(Result.Replace(Data, prefix + Data), "data"));
        }

        private static void Validate()
        {
            foreach (string target in new[] { "-oProxyCommand", "ops@-host", "ops@host;id", "ops@host name", "ops@host:22", "ops@@host", "ops@host\n" })
                Throws<ArgumentException>(() => RemoteAgentInstaller.ValidateSshTarget(target));
            RemoteAgentInstaller.ValidateSshTarget("ops@agent.example");
            RemoteAgentInstaller.ValidateSshTarget("ops@2001:db8::1");
            foreach (string path in new[] { "-rf", Temp + "/..", Temp + ";id", Temp + "\n/tmp/other", "/var/tmp/fm-agent-install.aB123z", Temp + "z" })
                Throws<FormatException>(() => RemoteAgentInstaller.ParseTempDirectory(path));
            Check(RemoteAgentInstaller.ParseTempDirectory(Temp + "\r\n") == Temp, "拒绝了合法 mktemp 路径");
        }

        private static void Success()
        {
            var log = new List<string>();
            var fake = new FakeRunner();
            var installer = new RemoteAgentInstaller(@"C:\Tools Folder\ssh.exe", @"C:\Tools Folder\scp.exe", fake);
            var options = Options();
            options.IdentityFile = @"C:\Key Folder\private-key";
            string jar = Path.GetTempFileName();
            try
            {
                options.LocalJarPath = jar;
                options.JarUrl = null;
                var result = installer.InstallAsync(options, log.Add, CancellationToken.None).GetAwaiter().GetResult();
                Check(result.DataToken == Data, "未返回数据安装结果");
                Check(fake.Calls.Count == 4 && fake.Calls[0].Args.Last() == "mktemp -d /tmp/fm-agent-install.XXXXXX", "未先分配远端目录");
                Check(fake.Calls[0].File.EndsWith("ssh.exe") && fake.Calls[1].File.EndsWith("scp.exe") && fake.Calls[2].File.EndsWith("scp.exe") && fake.Calls[3].File.EndsWith("ssh.exe"), "SSH/SCP 调用顺序错误");
                Check(fake.Calls[1].Args.Last() == "ops@agent.example:" + Temp + "/install-agent.sh" && fake.Calls[2].Args.Last().EndsWith("/file-manager-agent.jar"), "上传文件路径错误");
                Check(fake.Embedded.StartsWith("#!/", StringComparison.Ordinal) && fake.Embedded.Contains("FM_AGENT_INSTALL_RESULT"), "未上传真实安装脚本");
                Check(fake.Calls[0].Args.Contains(options.IdentityFile) && fake.Calls[1].Args.Contains(options.IdentityFile), "未使用指定私钥");
                Check(fake.Calls.All(call => !call.Args.Any(arg => arg.Contains("StrictHostKeyChecking=no") || arg.Contains("UserKnownHostsFile"))), "破坏了主机验证");
                string command = fake.Calls[3].Args.Last();
                Check(command.Contains("trap") && command.Contains("sudo -n bash") && command.Contains("--json-result") && command.Contains("'/srv/O'\"'\"'Brien $(touch bad)'"), "缺少 trap 或正确引用的参数");
                Check(log.Count >= 4 && log.All(line => !line.Contains(Admin) && !line.Contains(Data) && !line.Contains("unsafe diagnostic") && !line.Contains("FM_AGENT_INSTALL_RESULT")), "实时日志泄露脚本输出或凭据");
            }
            finally { File.Delete(jar); }
        }

        private static void ScpCommand()
        {
            const string windows = @"C:\Windows";
            const string ssh = @"C:\Windows\Sysnative\OpenSSH\ssh.exe";
            const string scp = @"C:\Windows\Sysnative\OpenSSH\scp.exe";
            Check(RemoteAgentInstaller.GetScpSshOverride(ssh, scp, false, true, windows) == null, "默认配套 OpenSSH 不应传 -S");
            Check(RemoteAgentInstaller.GetScpSshOverride(ssh, @"C:\Tools\scp.exe", true, true, windows) == @"C:\Windows\System32\OpenSSH\ssh.exe", "64 位自定义 SCP 不认识 Sysnative");
            Check(RemoteAgentInstaller.GetScpSshOverride(ssh, @"C:\Tools\scp.exe", true, false, windows) == ssh, "32 位 SCP 仍需要 Sysnative");
        }

        private static void BoundedCancellation()
        {
            string powershell = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.System), @"WindowsPowerShell\v1.0\powershell.exe");
            string Encode(string script) => Convert.ToBase64String(System.Text.Encoding.Unicode.GetBytes(script));
            string command = "Start-Process -NoNewWindow '" + powershell.Replace("'", "''") + "' -ArgumentList '-NoProfile -EncodedCommand " +
                Encode("Start-Sleep -Seconds 8") + "'; [Console]::Error.WriteLine('child-started'); Start-Sleep -Seconds 8";
            using (var cts = new CancellationTokenSource(TimeSpan.FromSeconds(12)))
            {
                var watch = new Stopwatch();
                Throws<OperationCanceledException>(() => new RemoteInstallProcessRunner().RunAsync(powershell,
                    new[] { "-NoProfile", "-EncodedCommand", Encode(command) }, (line, stderr) =>
                    {
                        if (stderr && line == "child-started") { watch.Start(); cts.Cancel(); }
                    }, cts.Token).GetAwaiter().GetResult());
                Check(watch.IsRunning && watch.Elapsed < TimeSpan.FromSeconds(4), "取消后仍等待继承管道的子进程自然退出");
            }
        }

        private static void Cleanup()
        {
            foreach (bool cancel in new[] { false, true })
            using (var cts = new CancellationTokenSource())
            {
                var fake = new FakeRunner { FailUpload = !cancel, CancelOnExecute = cancel ? cts : null };
                var installer = new RemoteAgentInstaller("ssh.exe", "scp.exe", fake);
                if (cancel) Throws<OperationCanceledException>(() => installer.InstallAsync(Options(), null, cts.Token).GetAwaiter().GetResult());
                else Throws<InvalidOperationException>(() => installer.InstallAsync(Options(), null, cts.Token).GetAwaiter().GetResult());
                var cleanup = fake.Calls.Last();
                Check(cleanup.File == "ssh.exe" && cleanup.Args.Last() == "rm -rf -- '" + Temp + "'" && !cleanup.Cancelled, "失败或取消后未独立尝试清理");
            }
        }

        private static void Check(bool value, string message) { if (!value) throw new Exception(message); }
        private static void Throws<T>(Action action) where T : Exception
        {
            try { action(); } catch (T) { return; }
            throw new Exception("未抛出 " + typeof(T).Name);
        }

        private sealed class FakeRunner : IRemoteInstallRunner
        {
            internal readonly List<(string File, string[] Args, bool Cancelled)> Calls = new List<(string, string[], bool)>();
            internal bool FailUpload;
            internal CancellationTokenSource CancelOnExecute;
            internal string Embedded;

            public Task<RemoteInstallProcessResult> RunAsync(string file, IReadOnlyList<string> args, Action<string, bool> onLine, CancellationToken cancellationToken)
            {
                Calls.Add((file, args.ToArray(), cancellationToken.IsCancellationRequested));
                string last = args.Last();
                if (last.StartsWith("mktemp ", StringComparison.Ordinal)) return Task.FromResult(new RemoteInstallProcessResult(0, Temp + "\n"));
                if (file.EndsWith("scp.exe", StringComparison.Ordinal))
                {
                    if (last.EndsWith("/install-agent.sh", StringComparison.Ordinal)) Embedded = File.ReadAllText(args[args.Count - 2]);
                    return Task.FromResult(new RemoteInstallProcessResult(FailUpload ? 1 : 0, ""));
                }
                if (last.StartsWith("rm -rf", StringComparison.Ordinal)) return Task.FromResult(new RemoteInstallProcessResult(0, ""));
                CancelOnExecute?.Cancel();
                cancellationToken.ThrowIfCancellationRequested();
                onLine?.Invoke("unsafe diagnostic " + Admin, true);
                onLine?.Invoke("Admin Token 文件：/opt/file-manager-agent/data/agent.token", true);
                onLine?.Invoke("Agent 已就绪：" + Data, true);
                onLine?.Invoke(Result, false);
                return Task.FromResult(new RemoteInstallProcessResult(0, Result + "\n"));
            }
        }
    }
}
