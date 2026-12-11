using System;
using System.Collections.Generic;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FileManagerStorageConsole
{
    public sealed partial class MainForm
    {
        private Task OpenRemoteAgentInstallerAsync()
        {
            var main = _session;
            if (!CanRegisterRemoteDatasource(main)) main = null;
            using (var dialog = new RemoteAgentInstallDialog(main != null, async (installed, name, cancellationToken) =>
            {
                cancellationToken.ThrowIfCancellationRequested();
                return installed.Mode == "control"
                    ? SaveInstalledControlProfile(installed, name)
                    : await RegisterInstalledDatasourceAsync(main, installed, name, cancellationToken);
            }))
            {
                dialog.ShowDialog(this);
            }
            return Task.CompletedTask;
        }

        private bool CanRegisterRemoteDatasource(Session session) =>
            IsCurrent(session) && SessionMatchesSelection(session) && session.Authenticated &&
            !session.ControlOffline && session.Info?.mainServerOnline == true;

        private string SaveInstalledControlProfile(RemoteAgentInstallResult installed, string name)
        {
            if (_store == null || _profileReadFailed || _closing)
                return "回填失败：本机主机档案不可写。";
            if (string.IsNullOrWhiteSpace(name)) return "回填失败：请指定主机档案名称。";
            List<HostProfile> updated;
            try { updated = _store.Load(); }
            catch (Exception) { return "回填失败：无法安全读取本机主机档案。"; }
            var matching = updated.Where(profile => string.Equals(profile.Name, name, StringComparison.Ordinal)).ToArray();
            if (matching.Length > 1) return "回填失败：本机有多个同名档案，请改用不同名称。";
            var previous = matching.SingleOrDefault();
            if (previous != null && MessageBox.Show(Form.ActiveForm ?? this,
                "这将替换同名档案的 Agent 地址、管理令牌和证书指纹。若正在使用该档案，将断开旧连接。是否更新？",
                "更新同名主机档案", MessageBoxButtons.YesNo, MessageBoxIcon.Warning, MessageBoxDefaultButton.Button2) != DialogResult.Yes)
                return "已取消覆盖同名档案；Agent 已安装。";

            HostProfile next;
            bool disconnect = false;
            try
            {
                // The app mutex excludes other consoles. Re-read in case an external
                // editor changed the file while the user was confirming the replacement.
                updated = _store.Load();
                var now = updated.Where(profile => string.Equals(profile.Name, name, StringComparison.Ordinal)).ToArray();
                if (now.Length > 1 || !SameStoredProfile(previous, now.SingleOrDefault()))
                    return "回填失败：同名档案已变化，请核对后手动保存。";
                int replacingIndex = previous == null ? -1 : updated.IndexOf(now[0]);
                var active = _session?.Profile;
                if (active != null)
                {
                    var activeMatches = updated.Where(profile => SameStoredProfile(profile, active)).ToArray();
                    int activeIndex = activeMatches.Length == 1 ? updated.IndexOf(activeMatches[0]) : -1;
                    disconnect = activeIndex < 0 || activeIndex == replacingIndex;
                    if (!disconnect) updated[activeIndex] = active;
                }
                next = new HostProfile
                {
                    Id = previous?.Id ?? Guid.NewGuid().ToString("N"),
                    Name = name,
                    BaseUrl = HostProfileStore.NormalizeBaseUrl(installed.Endpoint).GetLeftPart(UriPartial.Authority),
                    EncryptedToken = HostProfileStore.EncryptToken(installed.AdminToken),
                    TrustedCertSha256 = installed.CertSha256
                };
                if (replacingIndex < 0) updated.Add(next);
                else updated[replacingIndex] = next;
                _store.Save(updated);
            }
            catch (Exception)
            {
                // Neither process nor filesystem errors should echo installation credentials.
                return "回填失败：无法安全保存本机主机档案，请检查档案权限。";
            }
            if (disconnect) EndSession();
            _profiles = updated;
            BindHostTree(next);
            SetNotice("已保存远程安装的主机档案。", Good);
            return "已保存本机主机档案。control 只监听远端回环；外部访问须配置 SSH 转发或可信代理。";
        }

        private static bool SameStoredProfile(HostProfile a, HostProfile b) => a == null || b == null ? a == b :
            a.Id == b.Id && a.Name == b.Name && a.BaseUrl == b.BaseUrl && a.EncryptedToken == b.EncryptedToken &&
            a.TrustedCertSha256 == b.TrustedCertSha256 && a.LastConnectedAt == b.LastConnectedAt;

        private async Task<string> RegisterInstalledDatasourceAsync(Session main, RemoteAgentInstallResult installed, string name,
            CancellationToken cancellationToken)
        {
            if (!CanRegisterRemoteDatasource(main)) return "回填失败：安装时所选的主节点已经离线或断开。";
            if (!RemoteAgentInstaller.IsLiteralDataToken(installed.DataToken)) return "回填失败：安装结果未返回有效的字面 Data Token。";
            using (var operation = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken, main.Token))
            {
                using (var check = CancellationTokenSource.CreateLinkedTokenSource(operation.Token))
                {
                    check.CancelAfter(TimeSpan.FromSeconds(10));
                    try
                    {
                        var current = await main.Client.InfoAsync(check.Token);
                        if (current?.mainServerOnline != true || current.controlMode != "online" || !CanRegisterRemoteDatasource(main))
                            return "回填失败：未确认原主节点仍在线。";
                    }
                    catch (Exception) { return "回填失败：未确认原主节点仍在线。"; }
                }
                StorageDatasource source;
                try
                {
                    var config = new Dictionary<string, object> { ["endpoint"] = installed.Endpoint, ["dataToken"] = installed.DataToken };
                    if (!string.IsNullOrEmpty(installed.CertSha256)) config.Add("certSha256", installed.CertSha256);
                    var payload = PayloadBuilder.BuildSourcePayload(name, "REMOTE_AGENT", null, false, config);
                    // SaveDatasourceAsync uses POST when the ID is null (create).
                    source = await main.Client.SaveDatasourceAsync(null, payload, operation.Token);
                }
                catch (Exception)
                {
                    return "回填未确认：请先刷新主节点数据源列表，避免重复新增。";
                }
                string message;
                if (string.IsNullOrWhiteSpace(source?.id))
                    message = "主节点未返回有效的数据源 ID；请刷新列表核对。";
                else
                {
                    try
                    {
                        var tested = await main.Client.TestDatasourceAsync(PayloadBuilder.BuildTestDatasourcePayload(source.id), operation.Token);
                        message = tested?.healthy == true ? "已新增 REMOTE_AGENT 数据源，连通性测试通过。" :
                            "已新增 REMOTE_AGENT 数据源，但连通性测试未通过。";
                    }
                    catch (Exception)
                    {
                        message = "已新增 REMOTE_AGENT 数据源，但连通性测试未完成。";
                    }
                }
                if (IsCurrent(main) && !operation.IsCancellationRequested)
                {
                    try
                    {
                        if (!await RefreshAsync(main, includeInfo: false)) message += " 请手动刷新列表核对。";
                    }
                    catch (Exception) { message += " 请手动刷新列表核对。"; }
                }
                return message;
            }
        }
    }
}
