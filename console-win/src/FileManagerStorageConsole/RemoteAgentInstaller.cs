using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
using System.Web.Script.Serialization;

namespace FileManagerStorageConsole
{
    internal sealed class RemoteAgentInstallOptions
    {
        internal string SshTarget { get; set; }
        internal int SshPort { get; set; } = 22;
        internal string IdentityFile { get; set; }
        internal bool Sudo { get; set; }
        internal string Mode { get; set; } = "data";
        internal string LocalJarPath { get; set; }
        internal string JarUrl { get; set; }
        internal string ScriptUrl { get; set; }
        internal string BindAddress { get; set; }
        internal int Port { get; set; } = 19091;
        internal string EndpointHost { get; set; }
        internal string RootDirectory { get; set; }
    }

    internal sealed class RemoteAgentInstallResult
    {
        internal RemoteAgentInstallResult(string mode, string endpoint, string adminToken, string dataToken, string certSha256)
        {
            Mode = mode;
            Endpoint = endpoint;
            AdminToken = adminToken;
            DataToken = dataToken;
            CertSha256 = certSha256;
        }

        internal string Mode { get; }
        internal string Endpoint { get; }
        internal string AdminToken { get; }
        internal string DataToken { get; }
        internal string CertSha256 { get; }
    }

    internal sealed class RemoteAgentManualCommands
    {
        internal RemoteAgentManualCommands(string online, string offline) { Online = online; Offline = offline; }
        internal string Online { get; }
        internal string Offline { get; }
    }

    internal sealed class RemoteAgentInstaller
    {
        private const string ScriptResource = "FileManagerStorageConsole.InstallAgent.sh";
        private const string ResultPrefix = "FM_AGENT_INSTALL_RESULT=";
        internal const string ManualJarName = "file-manager-agent-2.0-beta-build162.jar";
        private const string UploadedJarName = "file-manager-agent.jar";
        private const string ScriptName = "install-agent.sh";
        private const string TempCommand = "mktemp -d /tmp/fm-agent-install.XXXXXX";
        private static readonly Regex TempPath = new Regex(@"\A/tmp/fm-agent-install\.[A-Za-z0-9]{6}\z", RegexOptions.CultureInvariant);
        private static readonly Regex Account = new Regex(@"\A[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,63}\z", RegexOptions.CultureInvariant);
        private static readonly Regex Host = new Regex(@"\A(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?\.)*[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?\.?\z", RegexOptions.CultureInvariant);
        private static readonly Regex Token = new Regex(@"\A[!-~]{32,4096}\z", RegexOptions.CultureInvariant);
        // The script emits a flat JSON object containing only strings and booleans. Match the exact JSON lexical rules
        // before decoding a string; JavaScriptSerializer alone accepts non-JSON forms and duplicate properties.
        private const string JsonString = @"""(?:[^""\\\x00-\x1f]|\\(?:[""\\/bfnrt]|u[0-9A-Fa-f]{4}))*""";
        private static readonly Regex JsonMember = new Regex(@"\G[ \t]*(?<key>" + JsonString + @")[ \t]*:[ \t]*(?<value>" + JsonString + @"|true|false)[ \t]*(?<end>[,}])", RegexOptions.CultureInvariant);
        private static readonly string[] RequiredResultKeys =
        {
            "ok", "action", "mode", "endpoint", "adminToken", "dataToken", "tlsEnabled", "certSha256", "version", "installDir", "rootDir", "serviceName"
        };
        private readonly string sshPath;
        private readonly string scpPath;
        private readonly IRemoteInstallRunner runner;
        private readonly string scpSshOverride;

        internal RemoteAgentInstaller() : this(FindTool("ssh.exe", "FM_SSH_EXE"), FindTool("scp.exe", "FM_SCP_EXE"), new RemoteInstallProcessRunner(),
            HasToolOverride("FM_SSH_EXE") || HasToolOverride("FM_SCP_EXE")) { }
        internal RemoteAgentInstaller(string sshPath, string scpPath) : this(sshPath, scpPath, new RemoteInstallProcessRunner()) { }
        internal RemoteAgentInstaller(string sshPath, string scpPath, IRemoteInstallRunner runner) : this(sshPath, scpPath, runner, true) { }
        private RemoteAgentInstaller(string sshPath, string scpPath, IRemoteInstallRunner runner, bool explicitPaths)
        {
            this.sshPath = sshPath;
            this.scpPath = scpPath;
            this.runner = runner;
            if (IsAvailable)
            {
                string windows = Environment.GetFolderPath(Environment.SpecialFolder.Windows);
                bool sysnative = sshPath.StartsWith(Path.Combine(windows, "Sysnative") + Path.DirectorySeparatorChar, StringComparison.OrdinalIgnoreCase);
                scpSshOverride = GetScpSshOverride(sshPath, scpPath, explicitPaths, sysnative && Is64BitExecutable(scpPath), windows);
            }
        }

        private static bool HasToolOverride(string variable) => !string.IsNullOrWhiteSpace(Environment.GetEnvironmentVariable(variable));

        internal static string GetScpSshOverride(string sshPath, string scpPath, bool explicitPaths, bool scpIs64Bit, string windowsDirectory)
        {
            if (!explicitPaths && string.Equals(Path.GetDirectoryName(sshPath), Path.GetDirectoryName(scpPath), StringComparison.OrdinalIgnoreCase)) return null;
            string prefix = Path.Combine(windowsDirectory, "Sysnative") + Path.DirectorySeparatorChar;
            return scpIs64Bit && sshPath.StartsWith(prefix, StringComparison.OrdinalIgnoreCase)
                ? Path.Combine(windowsDirectory, "System32", sshPath.Substring(prefix.Length)) : sshPath;
        }

        private static bool Is64BitExecutable(string path)
        {
            try
            {
                using (var pe = new BinaryReader(File.OpenRead(path)))
                {
                    if (pe.ReadUInt16() != 0x5a4d) return false;
                    pe.BaseStream.Position = 0x3c;
                    int offset = pe.ReadInt32();
                    if (offset < 0 || offset > pe.BaseStream.Length - 26) return false;
                    pe.BaseStream.Position = offset;
                    if (pe.ReadUInt32() != 0x4550) return false;
                    pe.BaseStream.Seek(20, SeekOrigin.Current);
                    return pe.ReadUInt16() == 0x20b;
                }
            }
            catch (IOException) { return false; }
            catch (UnauthorizedAccessException) { return false; }
        }

        internal bool IsAvailable => runner != null && !string.IsNullOrWhiteSpace(sshPath) && !string.IsNullOrWhiteSpace(scpPath);

        internal async Task<RemoteAgentInstallResult> InstallAsync(RemoteAgentInstallOptions options, Action<string> safeLog, CancellationToken cancellationToken)
        {
            if (!IsAvailable) throw new InvalidOperationException("未找到 ssh.exe 或 scp.exe，请安装 OpenSSH 或使用手动命令。");
            if (options == null) throw new ArgumentNullException(nameof(options));
            ValidateSshTarget(options.SshTarget);
            ValidatePort(options.SshPort, "SSH 端口");
            bool local = !string.IsNullOrEmpty(options.LocalJarPath);
            if (!local && string.IsNullOrEmpty(options.JarUrl)) throw new ArgumentException("请选择本地 JAR 或填写内网 JAR URL。");
            string arguments = BuildArguments(options, UploadedJarName);
            string localJar = local ? Path.GetFullPath(options.LocalJarPath) : null;
            if (local && !File.Exists(localJar)) throw new ArgumentException("找不到所选本地 JAR。");
            // Assemble all user-controlled arguments before the first await and do not reread the mutable UI draft.
            string target = options.SshTarget;
            string mode = options.Mode;
            string bash = Bash(options.Sudo);
            var ssh = ConnectionArguments(options, false).Concat(new[] { "--", FormatTarget(target, false) }).ToArray();
            var scp = ConnectionArguments(options, true).Concat(scpSshOverride == null ? new[] { "--" } : new[] { "-S", scpSshOverride, "--" }).ToArray();
            string scpTarget = FormatTarget(target, true);
            string localScript = null;
            string remoteTemp = null;
            bool completed = false;
            try
            {
                cancellationToken.ThrowIfCancellationRequested();
                localScript = Path.GetTempFileName();
                using (var resource = typeof(RemoteAgentInstaller).Assembly.GetManifestResourceStream(ScriptResource))
                using (var destination = new FileStream(localScript, FileMode.Truncate, FileAccess.Write, FileShare.None))
                {
                    if (resource == null) throw new InvalidOperationException("安装脚本资源缺失。");
                    await resource.CopyToAsync(destination, 81920, cancellationToken).ConfigureAwait(false);
                }
                safeLog?.Invoke("正在建立 SSH 连接并准备远端临时目录…");
                // Allow the allocation handshake a short independent window to receive the path for cleanup even if the user cancels.
                cancellationToken.ThrowIfCancellationRequested();
                using (var allocationTimeout = new CancellationTokenSource(TimeSpan.FromSeconds(20)))
                {
                    var allocation = await RunChecked(sshPath, ssh.Concat(new[] { TempCommand }), "创建远端临时目录", safeLog, allocationTimeout.Token).ConfigureAwait(false);
                    remoteTemp = ParseTempDirectory(allocation.Stdout);
                }
                cancellationToken.ThrowIfCancellationRequested();

                safeLog?.Invoke("正在上传嵌入的安装脚本…");
                await RunChecked(scpPath, scp.Concat(new[] { localScript, scpTarget + ":" + remoteTemp + "/" + ScriptName }), "上传安装脚本", safeLog, cancellationToken).ConfigureAwait(false);
                if (local)
                {
                    safeLog?.Invoke("正在上传本地 Agent JAR…");
                    await RunChecked(scpPath, scp.Concat(new[] { localJar, scpTarget + ":" + remoteTemp + "/" + UploadedJarName }), "上传本地 JAR", safeLog, cancellationToken).ConfigureAwait(false);
                }

                safeLog?.Invoke(local ? "正在启动远端安装；脚本将等待 Agent 就绪…" : "正在启动远端安装；目标主机将下载 JAR 并等待 Agent 就绪…");
                string cleanup = CleanupCommand(remoteTemp);
                // Keep the SSH login shell as the owner of the staging directory, including when the installer runs under sudo.
                // Use cd and a relative script/JAR pair so every remotely supplied path remains confined to the staging directory.
                string command = "trap " + QuotePosix(cleanup) + " EXIT; trap 'exit 129' HUP; trap 'exit 130' INT; trap 'exit 143' TERM; " +
                    "cd -- " + QuotePosix(remoteTemp) + " && " + bash + " " + QuotePosix("./" + ScriptName) + " " + arguments + " --json-result";
                var response = await RunChecked(sshPath, ssh.Concat(new[] { command }), "执行远端安装", safeLog, cancellationToken).ConfigureAwait(false);
                cancellationToken.ThrowIfCancellationRequested();
                var result = ParseResult(response.Stdout, mode);
                completed = true;
                safeLog?.Invoke("Agent 已就绪，已安全读取安装结果。");
                return result;
            }
            catch (OperationCanceledException) when (!cancellationToken.IsCancellationRequested)
            {
                throw new InvalidOperationException("准备远端临时目录超时；请检查 SSH 连通性。");
            }
            finally
            {
                if (!completed && remoteTemp != null)
                {
                    safeLog?.Invoke("正尝试清理远端临时目录…");
                    try
                    {
                        using (var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(12)))
                            await RunChecked(sshPath, ssh.Concat(new[] { CleanupCommand(remoteTemp) }), "清理远端临时目录", null, timeout.Token).ConfigureAwait(false);
                    }
                    catch (Exception) { safeLog?.Invoke("未能确认远端临时目录已清理；远端安装可能仍在运行。"); }
                }
                if (localScript != null)
                {
                    try { File.Delete(localScript); }
                    catch (IOException) { }
                    catch (UnauthorizedAccessException) { }
                }
            }
        }

        internal static RemoteAgentManualCommands BuildManualCommands(RemoteAgentInstallOptions options)
        {
            if (options == null) throw new ArgumentNullException(nameof(options));
            string arguments = BuildArguments(options, ManualJarName);
            string bash = options.Sudo ? "sudo bash" : "bash";
            string online = null;
            if (!string.IsNullOrEmpty(options.ScriptUrl))
            {
                string url = ValidateUrl(options.ScriptUrl, "脚本 URL");
                if (!url.StartsWith("https://", StringComparison.OrdinalIgnoreCase)) throw new ArgumentException("在线安装仅接受可信的 HTTPS 脚本 URL。");
                string pipeline = "curl -q -fsSL --proto '=https' --proto-redir '=https' -- " +
                    QuotePosix(url) + " | " + bash + " -s -- " + arguments;
                online = "bash -o pipefail -c " + QuotePosix(pipeline);
            }
            return new RemoteAgentManualCommands(online, bash + " " + QuotePosix("./" + ScriptName) + " " + arguments);
        }

        private static string BuildArguments(RemoteAgentInstallOptions options, string remoteJarName)
        {
            if (options.Mode != "data" && options.Mode != "control") throw new ArgumentException("请选择 data 或 control 安装模式。");
            ValidatePort(options.Port, "监听端口");
            var args = new List<string>();
            void Option(string key, string value) { args.Add(key + " " + QuotePosix(value)); }
            Option("--mode", options.Mode);
            bool local = !string.IsNullOrEmpty(options.LocalJarPath);
            bool url = !string.IsNullOrEmpty(options.JarUrl);
            if (local && url) throw new ArgumentException("本地 JAR 和内网 JAR URL 只能选一项。");
            if (url) Option("--url", ValidateUrl(options.JarUrl, "JAR URL"));
            else Option("--jar", "./" + remoteJarName);
            Option("--port", options.Port.ToString(CultureInfo.InvariantCulture));
            if (!string.IsNullOrEmpty(options.BindAddress))
            {
                string bind = options.BindAddress;
                if (!IsIpv6(bind) && !(Regex.IsMatch(bind, @"\A(?:[0-9]{1,3}\.){3}[0-9]{1,3}\z") && IPAddress.TryParse(bind, out _)))
                    throw new ArgumentException("监听地址必须为 IPv4 或 IPv6 地址。");
                if (options.Mode == "control" && bind != "::1" && !bind.StartsWith("127.", StringComparison.Ordinal))
                    throw new ArgumentException("control 只能监听回环地址（127.0.0.1 或 ::1）。");
                Option("--bind", bind);
            }
            if (!string.IsNullOrEmpty(options.EndpointHost))
            {
                if (!ValidHost(Unbracket(options.EndpointHost))) throw new ArgumentException("对外主机必须是主机名或 IP，不含协议、路径或端口。");
                Option("--endpoint-host", options.EndpointHost);
            }
            if (options.Mode == "data" && !string.IsNullOrEmpty(options.RootDirectory))
            {
                if (!options.RootDirectory.StartsWith("/", StringComparison.Ordinal) || options.RootDirectory.Any(char.IsControl))
                    throw new ArgumentException("数据根目录必须为 Linux 绝对路径。");
                Option("--root-dir", options.RootDirectory);
            }
            return string.Join(" ", args);
        }

        private static string Bash(bool sudo) => sudo ? "sudo -n bash" : "bash";
        private static string CleanupCommand(string remoteTemp) => "rm -rf -- " + QuotePosix(remoteTemp);
        internal static string QuotePosix(string value)
        {
            if (value == null) throw new ArgumentNullException(nameof(value));
            if (value.IndexOf('\0') >= 0) throw new ArgumentException("命令参数不能含 NUL。");
            return "'" + value.Replace("'", "'\"'\"'") + "'";
        }

        private static string ValidateUrl(string value, string field)
        {
            if (value.Any(c => char.IsControl(c) || char.IsWhiteSpace(c)) || value.IndexOfAny(new[] { '\\', '#' }) >= 0 ||
                !Uri.TryCreate(value, UriKind.Absolute, out var uri) || (uri.Scheme != "https" && uri.Scheme != "http") ||
                string.IsNullOrEmpty(uri.Host) || !string.IsNullOrEmpty(uri.UserInfo) ||
                (value.IndexOf("://", StringComparison.Ordinal) < 0 || value.Substring(value.IndexOf("://", StringComparison.Ordinal) + 3).Split('/', '?')[0].Contains("@")))
                throw new ArgumentException(field + "必须是没有用户信息或片段的 HTTP(S) 地址。");
            return value;
        }

        private static void ValidatePort(int port, string field)
        {
            if (port < 1 || port > 65535) throw new ArgumentException(field + "必须为 1–65535。");
        }

        internal static void ValidateSshTarget(string target)
        {
            var split = (target ?? "").Split('@');
            if (split.Length > 2 || (split.Length == 2 && !Account.IsMatch(split[0])) || !ValidHost(Unbracket(split[split.Length - 1])))
                throw new ArgumentException("SSH 目标须为 [用户@]主机名或 IP；端口请单独填写。");
        }

        private static bool ValidHost(string host) => host.Length <= 253 && (Host.IsMatch(host) || IsIpv6(host));
        private static bool IsIpv6(string host) => Regex.IsMatch(host, @"\A[0-9a-fA-F:.]+\z") &&
            IPAddress.TryParse(host, out var ip) && ip.AddressFamily == AddressFamily.InterNetworkV6;
        private static string Unbracket(string host) => host.StartsWith("[", StringComparison.Ordinal) && host.EndsWith("]", StringComparison.Ordinal) && IsIpv6(host.Substring(1, host.Length - 2))
            ? host.Substring(1, host.Length - 2) : host;

        private static string FormatTarget(string target, bool scp)
        {
            int at = target.LastIndexOf('@');
            string host = Unbracket(target.Substring(at + 1));
            return target.Substring(0, at + 1) + (scp && IsIpv6(host) ? "[" + host + "]" : host);
        }

        private static IEnumerable<string> ConnectionArguments(RemoteAgentInstallOptions options, bool scp)
        {
            var args = new List<string>
            {
                scp ? "-P" : "-p", options.SshPort.ToString(CultureInfo.InvariantCulture), "-o", "BatchMode=yes",
                "-o", "StrictHostKeyChecking=yes", "-o", "ControlPath=none", "-o", "ConnectTimeout=10", "-o", "ServerAliveInterval=15", "-o", "ServerAliveCountMax=2"
            };
            if (!scp) args.Add("-T");
            if (!string.IsNullOrEmpty(options.IdentityFile))
            {
                args.Add("-i");
                args.Add(Path.GetFullPath(options.IdentityFile));
                args.Add("-o");
                args.Add("IdentitiesOnly=yes");
            }
            return args;
        }

        internal static string ParseTempDirectory(string output)
        {
            string path = (output ?? "").TrimEnd('\r', '\n');
            if (!TempPath.IsMatch(path)) throw new FormatException("SSH 未返回有效的远端临时目录；已停止上传。");
            return path;
        }

        internal static RemoteAgentInstallResult ParseResult(string stdout, string expectedMode)
        {
            FormatException Invalid() => new FormatException("安装脚本未返回唯一、完整且有效的安装结果。为防止凭据泄漏，未显示原始输出。");
            if (string.IsNullOrEmpty(stdout) || stdout.Length > 65536) throw Invalid();
            string[] found = stdout.Split('\n').Select(line => line.EndsWith("\r", StringComparison.Ordinal) ? line.Substring(0, line.Length - 1) : line)
                .Where(line => line.TrimStart().StartsWith(ResultPrefix, StringComparison.Ordinal)).ToArray();
            if (found.Length != 1 || !found[0].StartsWith(ResultPrefix + "{", StringComparison.Ordinal)) throw Invalid();
            string lineValue = found[0];
            int offset = ResultPrefix.Length + 1;
            var fields = new Dictionary<string, object>(StringComparer.Ordinal);
            var decoder = new JavaScriptSerializer();
            while (offset < lineValue.Length)
            {
                var match = JsonMember.Match(lineValue, offset);
                if (!match.Success) throw Invalid();
                string key;
                object value;
                try
                {
                    key = decoder.Deserialize<string>(match.Groups["key"].Value);
                    string raw = match.Groups["value"].Value;
                    value = raw[0] == '"' ? (object)decoder.Deserialize<string>(raw) : raw == "true";
                }
                catch (ArgumentException) { throw Invalid(); }
                catch (InvalidOperationException) { throw Invalid(); }
                if (!RequiredResultKeys.Contains(key, StringComparer.Ordinal) || fields.ContainsKey(key)) throw Invalid();
                fields.Add(key, value);
                offset += match.Length;
                bool end = match.Groups["end"].Value == "}";
                if (end != (offset == lineValue.Length)) throw Invalid();
                if (end) break;
            }
            if (fields.Count != RequiredResultKeys.Length || !Equals(fields["ok"], true) || !Equals(fields["action"], "install") ||
                (expectedMode != "data" && expectedMode != "control") || !Equals(fields["mode"], expectedMode) ||
                !(fields["tlsEnabled"] is bool tls)) throw Invalid();
            string StringField(string key) => fields[key] as string ?? throw Invalid();
            string endpoint = StringField("endpoint"), pin = StringField("certSha256");
            string admin = StringField("adminToken"), data = StringField("dataToken");
            if (endpoint != endpoint.Trim() || endpoint.IndexOf(admin, StringComparison.OrdinalIgnoreCase) >= 0 ||
                (data.Length != 0 && endpoint.IndexOf(data, StringComparison.OrdinalIgnoreCase) >= 0)) throw Invalid();
            Uri origin;
            try { origin = HostProfileStore.NormalizeBaseUrl(endpoint); }
            catch (ArgumentException) { throw Invalid(); }
            if (origin.Scheme != (tls ? "https" : "http") || origin.Port < 1 || !Token.IsMatch(admin) ||
                (expectedMode == "control" ? data.Length != 0 : !IsLiteralDataToken(data) || admin == data) ||
                (tls ? !Regex.IsMatch(pin, @"\A[0-9a-fA-F]{64}\z") : pin.Length != 0) ||
                !Regex.IsMatch(StringField("version"), @"\A[A-Za-z0-9._+-]+\z") ||
                !Regex.IsMatch(StringField("serviceName"), @"\A[A-Za-z0-9][A-Za-z0-9_.-]{0,79}\z") ||
                !ResultPath(StringField("installDir")) || (expectedMode == "data" ? !ResultPath(StringField("rootDir")) : StringField("rootDir").Length != 0)) throw Invalid();
            if (tls) pin = string.Join(":", Enumerable.Range(0, 32).Select(index => pin.Substring(index * 2, 2).ToUpperInvariant()));
            return new RemoteAgentInstallResult(expectedMode, origin.GetLeftPart(UriPartial.Authority),
                expectedMode == "control" ? admin : null, expectedMode == "data" ? data : null, tls ? pin : null);
        }

        internal static bool IsLiteralDataToken(string token) => token != null && Token.IsMatch(token) &&
            !token.StartsWith("env:", StringComparison.OrdinalIgnoreCase) && !token.StartsWith("file:", StringComparison.OrdinalIgnoreCase) &&
            !token.StartsWith("enc:", StringComparison.OrdinalIgnoreCase);

        private static bool ResultPath(string path) => path.StartsWith("/", StringComparison.Ordinal) && !path.Any(char.IsControl);

        private async Task<RemoteInstallProcessResult> RunChecked(string program, IEnumerable<string> args, string phase, Action<string> log, CancellationToken cancellationToken)
        {
            var result = await runner.RunAsync(program, args.ToArray(), (line, stderr) =>
            {
                if (stderr && log != null)
                {
                    string safe = SafeDiagnostic(line);
                    if (safe != null) log(safe);
                }
            }, cancellationToken).ConfigureAwait(false);
            if (result.ExitCode != 0)
                throw new InvalidOperationException(phase + "失败（退出码 " + result.ExitCode.ToString(CultureInfo.InvariantCulture) + "）；原始输出可能含凭据，未显示。");
            return result;
        }

        private static string SafeDiagnostic(string line)
        {
            // On startup failure install-agent.sh dumps Agent journal lines BEFORE any result. Those lines can include
            // raw admin/data credentials, and success notes can contain dynamic paths. Never forward any remote text.
            switch (line)
            {
                case "Host key verification failed.": return "SSH 主机密钥验证失败；请先在终端核对并登记该主机密钥。";
                case "sudo: a password is required": return "sudo 需要密码：自动安装只支持 sudo -n。";
                case "错误：需要 Java 17 或更新版本。可通过 --java-bin 指定 Java。": return "目标主机需要 Java 17 或更新版本。";
                case "错误：下载 JAR 失败": return "目标主机下载 JAR 失败，请检查目标机到 JAR URL 的可达性。";
                case "错误：systemd 不可用；请使用 --no-systemd": return "目标主机没有可用的 systemd；请使用手动安装。";
                case "错误：管理 systemd 服务需要 root；也可用 --no-systemd 在当前用户下运行": return "管理远端 systemd 需要 root；可使用 sudo -n 或手动安装。";
                case "错误：已有 Agent 安装，请使用 --upgrade": return "检测到已有 Agent；请在远端使用手动升级。";
                case "错误：Agent 未就绪；请检查日志，可卸载或用 --upgrade 重试": return "Agent 未在目标机就绪；请在远端检查服务日志并保护其中的凭据。";
                case "安全提示：HTTP 不加密令牌和业务数据，只应在隔离可信内网使用。": return "HTTP 不加密令牌和业务数据，只应在隔离可信内网使用。";
                default: return null;
            }
        }

        private static string FindTool(string name, string overrideVariable)
        {
            string path = Environment.GetEnvironmentVariable(overrideVariable);
            if (!string.IsNullOrWhiteSpace(path)) return Path.IsPathRooted(path) && File.Exists(path) ? Path.GetFullPath(path) : null;
            string windows = Environment.GetFolderPath(Environment.SpecialFolder.Windows);
            string system = Environment.Is64BitOperatingSystem && !Environment.Is64BitProcess ? "Sysnative" : "System32";
            var dirs = new[] { Path.Combine(windows, system, "OpenSSH") }.Concat((Environment.GetEnvironmentVariable("PATH") ?? "").Split(';'));
            foreach (string entry in dirs)
            {
                string dir = entry.Trim().Trim('"');
                if (dir.Length == 0 || !Path.IsPathRooted(dir)) continue;
                try
                {
                    string candidate = Path.Combine(dir, name);
                    if (File.Exists(candidate)) return candidate;
                }
                catch (ArgumentException) { }
            }
            return null;
        }
    }
}
