using System;
using System.Collections.Generic;
using System.Drawing;
using System.Globalization;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FileManagerStorageConsole
{
    public sealed partial class MainForm : Form
    {
        private readonly Label _sourceStatus = Line();
        private readonly Label _zoneStatus = Line();
        private readonly DataGridView _sourceGrid = CreateGrid("数据源列表");
        private readonly DataGridView _zoneGrid = CreateGrid("文件区列表");
        private readonly ComboBox _zoneFilter = new ComboBox { DropDownStyle = ComboBoxStyle.DropDownList, Width = 206, DisplayMember = nameof(SourceChoice.Name), AccessibleName = "按数据源筛选文件区" };
        private readonly Button _addHost = ActionButton("新增");
        private readonly Button _editHost = ActionButton("编辑");
        private readonly Button _deleteHost = ActionButton("移除");
        private readonly Button _connect = ActionButton("连接");
        private readonly Button _disconnect = ActionButton("断开");
        private readonly Button _refresh = ActionButton("刷新全部");
        private readonly Button _remoteInstall = ActionButton("远程安装 Agent");
        private readonly Button _addSource = ActionButton("新增数据源");
        private readonly Button _editSource = ActionButton("编辑");
        private readonly Button _testSource = ActionButton("测试连接");
        private readonly Button _toggleSource = ActionButton("启用 / 停用");
        private readonly Button _defaultSource = ActionButton("设为默认");
        private readonly Button _scanSource = ActionButton("扫描导入");
        private readonly Button _deleteSource = ActionButton("删除数据源");
        private readonly Button _addZone = ActionButton("新建文件区");
        private readonly Button _scanZone = ActionButton("扫描导入");
        private readonly Button _deleteZone = ActionButton("删除 / 解除纳管");
        private readonly Button _replication = ActionButton("副本与容灾...");
        private List<HostProfile> _profiles = new List<HostProfile>();
        private Session _session;
        private object _busyOperation;
        private bool _closing;
        private bool _rendering;
        private bool _profileReadFailed;
        private string _sourceSummary;
        private string _zoneSummary;
        private string _healthText;
        private Color _healthTone;
        private string _replicationText;
        private string _replicationHint;
        private Color _replicationTone;

        public MainForm() : this(true) { }

        internal MainForm(bool loadProfiles)
        {
            _store = loadProfiles ? new HostProfileStore() : null;
            AutoScaleDimensions = new SizeF(96F, 96F);
            AutoScaleMode = AutoScaleMode.Dpi;
            Font = ConsoleTheme.UiFont;
            StartPosition = FormStartPosition.CenterScreen;
            ClientSize = new Size(1280, 770);
            MinimumSize = new Size(900, 590);
            BuildLayout();
            Icon = ConsoleTheme.CreateIcon();
            WireEvents();
            ApplyTheme(loadProfiles ? ConsoleTheme.Load() : ConsoleTheme.Light);
            ResetHostInformation();
            RenderInventory();
            if (loadProfiles) LoadProfiles();
            else SetNotice("就绪", Muted);
            UpdateAvailability();
        }

        private sealed class Session
        {
            public Session(HostProfile profile, AgentApiClient client, CertificatePinValidator certificate, bool https)
            {
                Profile = profile;
                Client = client;
                Certificate = certificate;
                Https = https;
            }

            public HostProfile Profile { get; }
            public AgentApiClient Client { get; }
            public CertificatePinValidator Certificate { get; }
            public bool Https { get; }
            public bool Authenticated { get; set; }
            public AgentInfo Info { get; set; }
            public bool OfflineResponse { get; set; }
            public bool ControlOffline => OfflineResponse || Info?.controlMode == "offline";
            public string InfoError { get; set; }
            public readonly CancellationTokenSource Cancellation = new CancellationTokenSource();
            public CancellationToken Token => Cancellation.Token;
            public StorageDatasource[] Sources { get; set; } = new StorageDatasource[0];
            public StorageZone[] Zones { get; set; } = new StorageZone[0];
            public bool SourcesFresh { get; set; }
            public bool ZonesFresh { get; set; }
            public string SourceError { get; set; }
            public string ZoneError { get; set; }
            public string ProfileSaveError { get; set; }
        }

        private sealed class SourceChoice
        {
            public SourceChoice(string id, string name) { Id = id; Name = name; }
            public string Id { get; }
            public string Name { get; }
            public override string ToString() => Name;
        }

        private void WireEvents()
        {
            WireNavigation();
            _sourceGrid.CurrentCellChanged += (sender, args) => UpdateAvailability();
            _zoneGrid.CurrentCellChanged += (sender, args) => UpdateAvailability();
            _zoneFilter.SelectedIndexChanged += (sender, args) =>
            {
                if (_rendering || _closing) return;
                RenderFilteredZones();
                UpdateAvailability();
            };
            BindAction(_addHost, async () => await RunBusyAsync(() => EditProfileAsync(null)));
            BindAction(_editHost, async () => await RunBusyAsync(() => EditProfileAsync(SelectedProfile)));
            BindAction(_deleteHost, async () => await RunBusyAsync(DeleteProfileAsync));
            BindAction(_connect, async () => await RunBusyAsync(ConnectAsync));
            BindAction(_disconnect, () =>
            {
                if (_session == null) return;
                bool pending = _busyOperation != null;
                EndSession();
                SetNotice(pending ? "已断开。若请求已送达主机，服务端仍可能完成该操作。" : "已断开。", Muted);
            });
            BindAction(_refresh, async () => await RunSessionAsync("刷新", async session =>
            {
                SetNotice("正在刷新主机信息、数据源和文件区…", Muted);
                if (await RefreshAsync(session) && IsCurrent(session)) SetNotice("已刷新当前主机。", Good);
            }));
            BindAction(_remoteInstall, async () => await RunBusyAsync(OpenRemoteAgentInstallerAsync));
            BindAction(_addSource, async () => await RunSessionAsync("新增数据源", session => EditDatasourceAsync(session, null)));
            BindAction(_editSource, async () => await WithSourceAsync("编辑数据源", EditDatasourceAsync));
            BindAction(_testSource, async () => await WithSourceAsync("测试连接", TestDatasourceAsync));
            BindAction(_toggleSource, async () => await WithSourceAsync("更新启用状态", ToggleDatasourceAsync));
            BindAction(_defaultSource, async () => await WithSourceAsync("设置默认数据源", DefaultDatasourceAsync));
            BindAction(_deleteSource, async () => await WithSourceAsync("删除数据源", DeleteDatasourceAsync));
            BindAction(_scanSource, async () => await WithSourceAsync("扫描文件区", ScanImportAsync));
            BindAction(_addZone, async () => await RunSessionAsync("新建文件区", CreateZoneAsync));
            BindAction(_scanZone, async () => await RunSessionAsync("扫描文件区", ChooseScanSourceAsync));
            BindAction(_replication, async () => await RunSessionAsync("副本与容灾", OpenReplicationAsync));
            BindAction(_deleteZone, async () => await RunSessionAsync("删除文件区", DeleteZoneAsync));
        }

        private HostProfile SelectedProfile => _hosts.SelectedNode?.Tag as HostProfile ?? _hosts.SelectedNode?.Parent?.Tag as HostProfile;
        private StorageDatasource SelectedSource => _sourceGrid.CurrentRow?.Tag as StorageDatasource;
        private StorageZone SelectedZone => _zoneGrid.CurrentRow?.Tag as StorageZone;
        private string FilterId => (_zoneFilter.SelectedItem as SourceChoice)?.Id;
        private bool IsCurrent(Session session) => !_closing && !IsDisposed && session != null && ReferenceEquals(session, _session);

        private async Task RunBusyAsync(Func<Task> action)
        {
            if (_busyOperation != null || _closing || IsDisposed) return;
            var operation = new object();
            _busyOperation = operation;
            UpdateAvailability();
            try { await action(); }
            catch (Exception ex)
            {
                if (!_closing && ReferenceEquals(_busyOperation, operation)) SetNotice(TextOf(ex), Error);
            }
            finally
            {
                // An explicit disconnect can already have started another operation on another host.
                if (ReferenceEquals(_busyOperation, operation))
                {
                    _busyOperation = null;
                    UpdateAvailability();
                }
            }
        }

        private Task RunSessionAsync(string operation, Func<Session, Task> action) => RunBusyAsync(async () =>
        {
            Session session = _session;
            if (!IsCurrent(session) || !session.Authenticated || !SessionMatchesSelection(session)) return;
            try { await action(session); }
            catch (Exception ex)
            {
                if (!HandleUnauthorized(session, ex) && IsCurrent(session) && !HandleControlOffline(session, ex))
                    SetNotice(operation + "失败：" + TextOf(ex), Error);
            }
        });

        private Task WithSourceAsync(string operation, Func<Session, StorageDatasource, Task> action) => RunSessionAsync(operation, session =>
        {
            StorageDatasource source = SelectedSource;
            return session.SourcesFresh && source != null ? action(session, source) : Task.CompletedTask;
        });

        private void UpdateAvailability()
        {
            if (_rendering || _closing || IsDisposed) return;
            bool idle = _busyOperation == null;
            HostProfile profile = SelectedProfile;
            bool connected = _session != null && _session.Authenticated;
            bool viewingConnectedHost = connected && SessionMatchesSelection(_session);
            bool canUse = idle && viewingConnectedHost;
            bool canManage = canUse && !_session.ControlOffline;
            bool haveSources = canManage && _session.SourcesFresh;
            bool haveZones = canManage && _session.ZonesFresh;
            StorageDatasource source = haveSources ? SelectedSource : null;
            StorageZone zone = haveZones ? SelectedZone : null;
            bool activeProfile = IsSessionProfile(_session, profile);
            _hosts.Enabled = idle;
            _addHost.Enabled = idle && !_profileReadFailed;
            _editHost.Enabled = idle && !_profileReadFailed && profile != null && !activeProfile;
            _deleteHost.Enabled = _editHost.Enabled;
            _connect.Enabled = idle && profile != null && _session == null;
            _disconnect.Enabled = _session != null;
            _disconnect.Text = connected ? "断开" : "取消连接";
            _refresh.Enabled = canUse;
            _remoteInstall.Enabled = idle;
            _addSource.Enabled = canManage;
            _editSource.Enabled = source != null;
            _testSource.Enabled = source != null;
            _toggleSource.Text = source == null ? "启用 / 停用" : source.enabled ? "停用" : "启用";
            _toggleSource.Enabled = source != null && (!source.defaultSource || !source.enabled);
            _defaultSource.Enabled = source != null && source.enabled && !source.defaultSource;
            _scanSource.Enabled = source != null && source.enabled;
            _deleteSource.Enabled = source != null && !source.defaultSource && source.zoneCount == 0;
            // Keep the read-only grids active during refresh. Action buttons remain disabled while busy.
            _sourceGrid.Enabled = viewingConnectedHost;
            _zoneGrid.Enabled = viewingConnectedHost;
            _zoneFilter.Enabled = canUse && _zoneFilter.Items.Count > 1;
            _addZone.Enabled = haveSources && _session.Sources.Any(item => item.enabled && !item.readOnly);
            _scanZone.Enabled = haveSources && _session.Sources.Any(item => item.enabled);
            _deleteZone.Enabled = zone != null && !string.IsNullOrEmpty(ZoneId(zone));
            _replication.Enabled = _deleteZone.Enabled && haveSources;

            UpdateCommandSurfaces();
        }

        private void LoadProfiles()
        {
            try
            {
                _profiles = _store.Load();
                BindProfiles(null);
                SetNotice("选择一个主机档案后点击“连接”；不会自动连接。", Muted);
            }
            catch (Exception ex)
            {
                _profileReadFailed = true;
                SetNotice("无法读取主机档案，已停用档案编辑以免覆盖原文件。修复后请重新打开：" + TextOf(ex), Error);
            }
        }

        private void BindProfiles(string selectedId) => BindHostTree(selectedId == null ? null : _profiles.Find(profile => profile.Id == selectedId));

        private Task EditProfileAsync(HostProfile original)
        {
            if (_profileReadFailed || IsSessionProfile(_session, original)) return Task.CompletedTask;
            using (var editor = new HostProfileDialog(original))
            {
                if (editor.ShowDialog(this) != DialogResult.OK || _closing) return Task.CompletedTask;
                var updated = new List<HostProfile>(_profiles);
                if (original == null) updated.Add(editor.Profile);
                else updated[updated.IndexOf(original)] = editor.Profile;
                SaveProfilesSelecting(updated, editor.Profile, "已保存主机档案。");
            }
            return Task.CompletedTask;
        }

        private Task DeleteProfileAsync()
        {
            HostProfile profile = SelectedProfile;
            if (_profileReadFailed || profile == null || IsSessionProfile(_session, profile)) return Task.CompletedTask;
            if (Confirm("移除主机档案", $"移除本地档案「{profile.Name}」及其保存的 Token 和证书信任记录？不会修改远程主机。") && !_closing)
                SaveProfiles(_profiles.Where(item => !ReferenceEquals(item, profile)).ToList(), null, "已移除本地主机档案。");
            return Task.CompletedTask;
        }

        private void SaveProfiles(List<HostProfile> profiles, string selectedId, string success) =>
            SaveProfilesSelecting(profiles, selectedId == null ? null : profiles.Find(profile => profile.Id == selectedId), success);

        private void SaveProfilesSelecting(List<HostProfile> profiles, HostProfile selectedProfile, string success)
        {
            try { _store?.Save(profiles); }
            catch (Exception ex) { SetNotice("无法写入主机档案：" + TextOf(ex), Error); return; }
            _profiles = profiles;
            BindHostTree(selectedProfile);
            SetNotice(success, Good);
        }

        private async Task ConnectAsync()
        {
            HostProfile profile = SelectedProfile;
            if (profile == null || _session != null) return;
            Session session = null;
            try
            {
                bool https = HostProfileStore.NormalizeBaseUrl(profile.BaseUrl).Scheme == Uri.UriSchemeHttps;
                string token = HostProfileStore.DecryptToken(profile.EncryptedToken);
                CertificatePinValidator certificate = https ? CertificateUi.Create(this, profile, () => IsCurrent(session)) : null;
                session = new Session(profile, new AgentApiClient(profile.BaseUrl, token, certificate), certificate, https);
                _session = session;
                UpdateHostPresentation();
                _hosts.Invalidate();
                RenderCertificate(session, null);
                SetNotice("正在连接并验证 Agent Token…", Muted);
                UpdateAvailability();
                // The TLS callback can ask the UI to confirm the pin; the UI only awaits the network task.
                CancellationToken tokenForRequest = session.Token;
                AgentInfo info = await Task.Run(() => session.Client.InfoAsync(tokenForRequest), tokenForRequest);
                if (!IsCurrent(session)) return;
                if (info == null || string.IsNullOrWhiteSpace(info.hostName))
                    throw new InvalidOperationException("无法识别 Agent 返回的主机信息，请核对地址。");

                session.Authenticated = true;
                RenderAgentInfo(session, info);
                PersistAuthenticatedProfile(session, connectedNow: true);
                UpdateAvailability();
                bool refreshed = await RefreshAsync(session, includeInfo: false);
                if (IsCurrent(session) && refreshed) SetNotice("已连接到「" + profile.Name + "」。", Good);
            }
            catch (Exception ex)
            {
                if (_closing || (session != null && !IsCurrent(session))) return;
                if (session != null) EndSession();
                SetNotice(ex is AgentApiException api && api.StatusCode == HttpStatusCode.Unauthorized
                    ? "连接失败：Agent Token 无效，请检查主机档案。" : "连接失败：" + TextOf(ex), Error);
            }
        }

        private void PersistAuthenticatedProfile(Session session, bool connectedNow = false)
        {
            if (_store == null || _profileReadFailed || !IsCurrent(session) || !session.Authenticated) return;
            HostProfile profile = session.Profile;
            string previousPin = profile.TrustedCertSha256;
            string acceptedPin = session.Certificate?.TrustedFingerprint;
            bool pinChanged = !string.IsNullOrEmpty(acceptedPin) && !string.Equals(previousPin, acceptedPin, StringComparison.Ordinal);
            if (!connectedNow && !pinChanged && session.ProfileSaveError == null) return;
            if (connectedNow) profile.LastConnectedAt = DateTimeOffset.UtcNow;
            if (pinChanged) profile.TrustedCertSha256 = acceptedPin;
            try
            {
                _store.Save(_profiles);
                session.ProfileSaveError = null;
            }
            catch (Exception ex)
            {
                profile.TrustedCertSha256 = previousPin;
                session.ProfileSaveError = "无法保存连接时间或证书信任：" + TextOf(ex);
            }
        }

        private void EndSession()
        {
            Session session = _session;
            _session = null;
            _busyOperation = null;
            if (session != null)
            {
                // Cancellation/disposal must not wait on the UI thread: a TLS callback may be invoking it.
                _ = Task.Run(() =>
                {
                    try { session.Cancellation.Cancel(); }
                    finally
                    {
                        session.Client?.Dispose();
                        session.Cancellation.Dispose();
                    }
                });
            }
            if (_closing || IsDisposed) return;
            ResetHostInformation();
            RenderInventory();
            UpdateAvailability();
        }

        protected override void OnLoad(EventArgs e)
        {
            base.OnLoad(e);
            Rectangle work = Screen.FromControl(this).WorkingArea;
            MinimumSize = new Size(Math.Min(MinimumSize.Width, work.Width), Math.Min(MinimumSize.Height, work.Height));
            int width = Math.Min(Width, work.Width);
            int height = Math.Min(Height, work.Height);
            int left = Math.Max(work.Left, Math.Min(Left, work.Right - width));
            int top = Math.Max(work.Top, Math.Min(Top, work.Bottom - height));
            Bounds = new Rectangle(left, top, width, height);
        }

        protected override void OnFormClosing(FormClosingEventArgs e)
        {
            base.OnFormClosing(e);
            if (!e.Cancel)
            {
                _closing = true;
                EndSession();
            }
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing && !_closing)
            {
                _closing = true;
                EndSession();
            }
            if (disposing) DisposeLayoutResources();
            base.Dispose(disposing);
        }

        private bool HandleUnauthorized(Session session, Exception ex)
        {
            if (!IsCurrent(session) || !(ex is AgentApiException api) || api.StatusCode != HttpStatusCode.Unauthorized) return false;
            EndSession();
            SetNotice("会话认证已失效；请检查 Token 后重新连接。", Error);
            return true;
        }

        private bool HandleControlOffline(Session session, Exception ex)
        {
            if (!IsCurrent(session) || !(ex is AgentApiException api) || api.StatusCode != HttpStatusCode.ServiceUnavailable ||
                api.Message != AgentApiClient.OfflineControlMessage) return false;
            if (!session.OfflineResponse)
            {
                session.OfflineResponse = true;
                session.InfoError = null;
                PresentOfflineControl(session, preserveNotice: false);
            }
            return true;
        }

        private void PresentOfflineControl(Session session, bool preserveNotice)
        {
            string message = session.InfoError == null ? AgentApiClient.OfflineControlMessage :
                "无法刷新 Agent 身份和状态：" + session.InfoError;
            session.Sources = Array.Empty<StorageDatasource>();
            session.Zones = Array.Empty<StorageZone>();
            session.SourcesFresh = session.ZonesFresh = false;
            session.SourceError = session.ZoneError = message;
            SetHealthStatus("存储健康：不可用", Warn);
            SetReplicationStatus("复制概览：不可用", Warn);
            RenderInventory();
            if (!preserveNotice) SetNotice(message, Warn);
        }

        private void ResetHostInformation()
        {
            SetHealthStatus("存储健康 —", Muted);
            SetReplicationStatus("备副本 — · 待处理 — · 死信 —", Muted);
            UpdateHostPresentation();
        }

        private void RenderAgentInfo(Session session, AgentInfo info)
        {
            session.Info = info;
            session.OfflineResponse = false;
            session.InfoError = null;
            UpdateHostPresentation();
        }

        private void RenderCertificate(Session session, AgentInfo info)
        {
            HostProfile profile = SelectedProfile ?? session?.Profile;
            _httpWarning = session != null ? !session.Https :
                Uri.TryCreate(profile?.BaseUrl, UriKind.Absolute, out Uri endpoint) && endpoint.Scheme == Uri.UriSchemeHttp;
            string origin;
            if (_httpWarning)
            {
                _fingerprintLabel.Text = "连接协议：";
                _fingerprint.Text = AgentApiClient.HttpTransportWarning;
                _fingerprint.AccessibleName = "连接协议";
                _fingerprintSource.Text = "";
                origin = AgentApiClient.HttpTransportWarning + "；管理令牌与请求以明文传输，不验证 TLS 证书。";
            }
            else
            {
                string observed = session?.Certificate?.ObservedFingerprint;
                string reported = info?.certSha256;
                string saved = profile?.TrustedCertSha256;
                _fingerprintLabel.Text = "TLS 指纹 (SHA-256):";
                _fingerprint.AccessibleName = "证书 SHA-256 指纹";
                _fingerprint.Text = FirstText(observed, reported, saved, "未固定指纹");
                (string label, string explanation) source = !string.IsNullOrWhiteSpace(observed)
                    ? ("本次握手", "本次 TLS 握手接收到的证书指纹")
                    : !string.IsNullOrWhiteSpace(reported)
                    ? ("Agent 自报", "Agent 报告的证书指纹（不是本次握手验证所得）")
                    : !string.IsNullOrWhiteSpace(saved)
                    ? ("本地固定", "本地档案中固定的证书指纹（不是本次握手验证所得）")
                    : ("待验证", "未固定证书指纹");
                _fingerprintSource.Text = source.label;
                origin = source.explanation;
            }
            _hostTls.Text = profile == null ? "—" : _httpWarning ? AgentApiClient.HttpTransportWarning :
                string.IsNullOrEmpty(profile.TrustedCertSha256) ? "未固定" : "指纹已固定";
            _hostTls.AccessibleDescription = _httpWarning ? origin : _hostTls.Text;
            _hints.SetToolTip(_hostTls, _hostTls.AccessibleDescription);
            _fingerprintSource.AccessibleDescription = origin;
            _hints.SetToolTip(_fingerprintSource, origin);
            _hints.SetToolTip(_fingerprint, _httpWarning ? origin : origin + " · " + _fingerprint.Text);
            _hints.SetToolTip(_fingerprintLabel, origin);
            _hints.SetToolTip(_copyFingerprint, "指纹来源：" + origin);
            UpdateCertificateColors();
        }

        private async Task<bool> RefreshAsync(Session session, bool includeInfo = true, bool preserveNotice = false)
        {
            if (!IsCurrent(session)) return false;
            bool infoRead = !includeInfo || await ReadAsync(session, () => session.Client.InfoAsync(session.Token),
                info => RenderAgentInfo(session, info), reason =>
                {
                    session.InfoError = reason;
                    UpdateHostPresentation();
                }, management: false);
            if (!IsCurrent(session)) return false;
            if (session.ControlOffline)
            {
                if (infoRead) PersistAuthenticatedProfile(session);
                PresentOfflineControl(session, preserveNotice);
                return false;
            }

            SetHealthStatus("正在检查存储…", Muted);
            _sourceStatus.Text = "正在读取数据源…";
            _zoneStatus.Text = "正在读取文件区…";
            var reads = new List<Task<bool>>
            {
                RefreshReplicationAsync(session),
                ReadAsync(session, () => session.Client.HealthAsync(session.Token), data =>
                {
                    int? healthy = data.datasources?.Length > 0 ? data.datasources.Count(source => source != null && source.enabled && source.healthy) : (int?)null;
                    SetHealthStatus(data.healthy ? $"存储健康{(healthy.HasValue ? $" {healthy}/{data.datasources.Length}" : "")}" :
                        "存储异常：" + Present(data.message), data.healthy ? Good : Error);
                }, reason =>
                {
                    SetHealthStatus("无法检查存储：" + reason, Error);
                }),
                ReadAsync(session, () => session.Client.ListDatasourcesAsync(session.Token), sources =>
                {
                    if (sources.Any(item => item == null || string.IsNullOrEmpty(item.id)))
                        throw new InvalidOperationException("Agent 返回了无效的数据源记录。");
                    session.Sources = sources;
                    session.SourcesFresh = true;
                    session.SourceError = null;
                }, reason =>
                {
                    session.SourcesFresh = false;
                    session.SourceError = "无法刷新数据源：" + reason;
                }),
                ReadAsync(session, () => session.Client.ListZonesAsync(session.Token), zones =>
                {
                    if (zones.Any(item => item == null || string.IsNullOrEmpty(ZoneId(item))))
                        throw new InvalidOperationException("Agent 返回了无效的文件区记录。");
                    session.Zones = zones;
                    session.ZonesFresh = true;
                    session.ZoneError = null;
                }, reason =>
                {
                    session.ZonesFresh = false;
                    session.ZoneError = "无法刷新文件区：" + reason;
                })
            };
            bool[] results = await Task.WhenAll(reads);
            if (!IsCurrent(session) || session.ControlOffline) return false;
            if (infoRead || results.Any(success => success)) PersistAuthenticatedProfile(session);
            RenderInventory();
            bool complete = infoRead && results.All(success => success);
            if (!complete && !preserveNotice) SetNotice("部分信息读取失败，请查看各区状态后重试。", Warn);
            return complete;
        }

        private Task<bool> RefreshReplicationAsync(Session session)
        {
            if (!IsCurrent(session)) return Task.FromResult(false);
            SetReplicationStatus("复制概览：正在读取…", Muted);
            return ReadAsync(session, () => session.Client.GetReplicationOverviewAsync(session.Token), data =>
            {
                SetReplicationStatus($"复制概览：备副本 {data.replicaCount:N0}　待处理 {data.pendingTaskCount:N0}　死信 {data.deadTaskCount:N0}",
                    data.deadTaskCount > 0 ? Error : Muted);
            }, reason =>
            {
                SetReplicationStatus("复制概览：不可用", Warn);
                _replicationHint += " · " + reason;
                UpdateOperationalStatus();
            });
        }

        private void SetHealthStatus(string text, Color color)
        {
            _healthText = text;
            _healthTone = color;
            UpdateOperationalStatus();
        }

        private void SetReplicationStatus(string text, Color color)
        {
            _replicationText = _replicationHint = text;
            _replicationTone = color;
            UpdateOperationalStatus();
        }

        private async Task<bool> ReadAsync<T>(Session session, Func<Task<T>> request, Action<T> show, Action<string> failed,
            bool management = true) where T : class
        {
            if (!IsCurrent(session)) return false;
            try
            {
                T result = await request();
                if (!IsCurrent(session) || (management && session.ControlOffline)) return false;
                if (result == null) throw new InvalidOperationException("Agent 未返回数据。");
                show(result);
                return true;
            }
            catch (Exception ex)
            {
                if (!HandleUnauthorized(session, ex) && IsCurrent(session) &&
                    !(management && (HandleControlOffline(session, ex) || session.ControlOffline))) failed(TextOf(ex));
                return false;
            }
        }

        private void RenderInventory()
        {
            string sourceId = SelectedSource?.id;
            string filterId = FilterId;
            _rendering = true;
            try
            {
                _sourceGrid.Rows.Clear();
                _zoneFilter.Items.Clear();
                _zoneFilter.Items.Add(new SourceChoice(null, "全部数据源"));
                Session session = SessionMatchesSelection(_session) && _session.Authenticated ? _session : null;
                if (session != null)
                {
                    var known = new HashSet<string>(StringComparer.Ordinal);
                    foreach (StorageDatasource source in session.Sources)
                    {
                        AddSourceRow(source);
                        if (known.Add(source.id)) _zoneFilter.Items.Add(new SourceChoice(source.id, Present(source.name)));
                    }
                    foreach (StorageZone zone in session.Zones)
                        if (!string.IsNullOrEmpty(zone.datasourceId) && known.Add(zone.datasourceId))
                            _zoneFilter.Items.Add(new SourceChoice(zone.datasourceId, FirstText(zone.datasourceName, zone.datasourceId)));
                }
                int existingFilter = _zoneFilter.Items.Cast<SourceChoice>().ToList().FindIndex(item => item.Id == filterId);
                _zoneFilter.SelectedIndex = Math.Max(0, existingFilter);
                RestoreSort(_sourceGrid);
                SelectRow(_sourceGrid, row => (row.Tag as StorageDatasource)?.id == sourceId);
                RenderFilteredZones();
                _sourceSummary = session == null ? "连接主机后查看数据源。" :
                    session.SourceError ?? (session.Sources.Length == 0 ? "还没有数据源。" : $"{PayloadBuilder.FormatCount(session.Sources.Length)} 项");
                _sourceStatus.ForeColor = session?.SourceError == null ? Muted : Error;
                UpdateInventoryCounts();
            }
            finally { _rendering = false; }
            UpdateAvailability();
        }

        private void AddSourceRow(StorageDatasource source)
        {
            var meter = PayloadBuilder.Capacity(source.usableSpaceBytes, source.totalSpaceBytes);
            string capacity = meter == null ? "—" : PayloadBuilder.FormatBytes(meter.Used) + " / " + PayloadBuilder.FormatBytes(source.totalSpaceBytes);
            string state = !source.enabled ? "已停用" : source.healthy ? "健康" : "异常";
            int index = _sourceGrid.Rows.Add("", Present(source.name), Present(source.type),
                (source.enabled ? "已启用" : "已停用") + (source.defaultSource ? " · 默认" : ""),
                source.readOnly ? "只读" : "可读写", state, capacity, FirstText(source.description, source.healthMessage));
            DataGridViewRow row = _sourceGrid.Rows[index];
            row.Tag = source;
            row.Cells[(int)SourceColumn.Name].ToolTipText = $"{Present(source.name)} · 文件区 {PayloadBuilder.FormatCount(source.zoneCount)}";
            row.Cells[(int)SourceColumn.Type].ToolTipText = SourceType(source.type);
            row.Cells[(int)SourceColumn.Health].ToolTipText = source.healthMessage;
            row.Cells[(int)SourceColumn.Description].ToolTipText = FirstText(source.description, source.healthMessage);
            if (meter != null) row.Cells[(int)SourceColumn.Capacity].ToolTipText = $"已用 {meter.Percent}% · 可用 {PayloadBuilder.FormatBytes(source.usableSpaceBytes)}";
            StyleSourceRow(row, source);
        }

        private void RenderFilteredZones()
        {
            bool wasRendering = _rendering;
            _rendering = true;
            try
            {
                string selectedId = SelectedZone == null ? null : ZoneId(SelectedZone);
                _zoneGrid.Rows.Clear();
                var session = SessionMatchesSelection(_session) ? _session : null;
                if (session?.Authenticated != true)
                {
                    _zoneSummary = "连接主机后查看文件区。";
                    _zoneStatus.ForeColor = Muted;
                    return;
                }
                string filter = FilterId;
                var sources = session.Sources.GroupBy(item => item.id, StringComparer.Ordinal)
                    .ToDictionary(group => group.Key, group => group.First(), StringComparer.Ordinal);
                foreach (StorageZone zone in session.Zones)
                {
                    if (filter != null && filter != zone.datasourceId) continue;
                    StorageDatasource source = null;
                    if (!string.IsNullOrEmpty(zone.datasourceId)) sources.TryGetValue(zone.datasourceId, out source);
                    string sourceType = FirstText(zone.datasourceType, source?.type);
                    int index = _zoneGrid.Rows.Add("", FirstText(zone.displayName, zone.physicalName),
                        FirstText(zone.datasourceName, source?.name, zone.datasourceId) + (sourceType == "—" ? "" : " · " + sourceType),
                        zone.readOnly ? "只读" : "可读写",
                        PayloadBuilder.FormatCount(zone.objectCount), PayloadBuilder.FormatBytes(zone.totalSize), Present(zone.statsUpdatedAt));
                    DataGridViewRow row = _zoneGrid.Rows[index];
                    row.Tag = zone;
                    row.Cells[(int)ZoneColumn.Name].ToolTipText = FirstText(zone.description, zone.physicalName);
                    row.Cells[(int)ZoneColumn.Source].ToolTipText = SourceType(FirstText(zone.datasourceType, source?.type));
                    row.Cells[(int)ZoneColumn.Statistics].ToolTipText = FirstText(zone.statsErrorMessage, zone.statsStatus, zone.statsUpdatedAt);
                    StyleZoneRow(row, zone);
                }
                RestoreSort(_zoneGrid);
                SelectRow(_zoneGrid, row => row.Tag is StorageZone zone && ZoneId(zone) == selectedId);
                _zoneSummary = session.ZoneError ?? (_zoneGrid.Rows.Count > 0
                    ? $"{PayloadBuilder.FormatCount(_zoneGrid.Rows.Count)} 项"
                    : filter == null ? "还没有已纳管的文件区。" : "该数据源下没有已纳管的文件区。");
                _zoneStatus.ForeColor = session.ZoneError == null ? Muted : Error;
            }
            finally { _rendering = wasRendering; }
        }

        private void StyleSourceRow(DataGridViewRow row, StorageDatasource source)
        {
            row.Cells[(int)SourceColumn.Type].Style.Font = ConsoleTheme.MonoFont;
            row.Cells[(int)SourceColumn.Type].Style.ForeColor = _theme.Teal;
            if (source.readOnly) row.Cells[(int)SourceColumn.Access].Style.ForeColor = Warn;
            ConsoleTheme.SetCellStatus(row.Cells[(int)SourceColumn.State], source.enabled ? Good : _theme.Hint);
            ConsoleTheme.SetCellStatus(row.Cells[(int)SourceColumn.Health], !source.enabled ? _theme.Hint : source.healthy ? Good : Error);
            row.Cells[(int)SourceColumn.Capacity].Style.Font = ConsoleTheme.MonoFont;
            double? usage = SourceUsage(source);
            if (usage.HasValue) ConsoleTheme.SetCellCapacity(row.Cells[(int)SourceColumn.Capacity], usage.Value);
        }

        private void StyleZoneRow(DataGridViewRow row, StorageZone zone)
        {
            if (zone.readOnly) row.Cells[(int)ZoneColumn.Access].Style.ForeColor = Warn;
            row.Cells[(int)ZoneColumn.Files].Style.Font = ConsoleTheme.MonoFont;
            row.Cells[(int)ZoneColumn.Size].Style.Font = ConsoleTheme.MonoFont;
            row.Cells[(int)ZoneColumn.Statistics].Style.Font = ConsoleTheme.MonoFont;
        }

        private void RestyleInventoryRows()
        {
            foreach (DataGridViewRow row in _sourceGrid.Rows)
                if (row.Tag is StorageDatasource source) StyleSourceRow(row, source);
            foreach (DataGridViewRow row in _zoneGrid.Rows)
                if (row.Tag is StorageZone zone) StyleZoneRow(row, zone);
        }

        private static double? SourceUsage(StorageDatasource source)
        {
            var meter = PayloadBuilder.Capacity(source.usableSpaceBytes, source.totalSpaceBytes);
            return meter == null ? (double?)null : (double)meter.Used / source.totalSpaceBytes.Value;
        }

        private static void CompareGridRows(object sender, DataGridViewSortCompareEventArgs args)
        {
            var grid = (DataGridView)sender;
            var a = grid.Rows[args.RowIndex1].Tag;
            var b = grid.Rows[args.RowIndex2].Tag;
            if (a is StorageDatasource left && b is StorageDatasource right && args.Column.Index == (int)SourceColumn.Capacity)
                args.SortResult = Nullable.Compare(SourceUsage(left), SourceUsage(right));
            else if (a is StorageZone zone1 && b is StorageZone zone2 && args.Column.Index == (int)ZoneColumn.Files)
                args.SortResult = Nullable.Compare(zone1.objectCount, zone2.objectCount);
            else if (a is StorageZone zoneA && b is StorageZone zoneB && args.Column.Index == (int)ZoneColumn.Size)
                args.SortResult = Nullable.Compare(zoneA.totalSize, zoneB.totalSize);
            else
                args.SortResult = StringComparer.CurrentCultureIgnoreCase.Compare(args.CellValue1?.ToString(), args.CellValue2?.ToString());
            args.Handled = true;
        }

        private static void RestoreSort(DataGridView grid)
        {
            if (grid.SortedColumn != null && grid.Rows.Count > 0)
                grid.Sort(grid.SortedColumn, grid.SortOrder == SortOrder.Descending ?
                    System.ComponentModel.ListSortDirection.Descending : System.ComponentModel.ListSortDirection.Ascending);
        }

        private static void SelectRow(DataGridView grid, Func<DataGridViewRow, bool> matches)
        {
            grid.ClearSelection();
            DataGridViewRow match = grid.Rows.Cast<DataGridViewRow>().FirstOrDefault(matches) ?? grid.Rows.Cast<DataGridViewRow>().FirstOrDefault();
            grid.CurrentCell = match?.Cells[1];
            if (match != null) match.Selected = true;
        }

        private async Task EditDatasourceAsync(Session session, StorageDatasource selected)
        {
            string id = selected?.id;
            StorageDatasource current = null;
            if (id != null)
            {
                SetNotice("正在读取数据源的最新配置…", Muted);
                current = await session.Client.GetDatasourceAsync(id, session.Token);
                if (!IsCurrent(session)) return;
                if (current == null || current.id != id) throw new InvalidOperationException("Agent 未返回所选数据源的配置。");
                PersistAuthenticatedProfile(session);
            }
            SetNotice("", Muted);
            using (var editor = new DatasourceEditorDialog(session.Client, current))
            {
                if (editor.ShowDialog(this) != DialogResult.OK || !IsCurrent(session)) return;
                await MutateAsync(session, "保存数据源", async () =>
                {
                    await session.Client.SaveDatasourceAsync(id, editor.Payload, session.Token);
                    return "已保存数据源。";
                });
            }
        }

        private async Task TestDatasourceAsync(Session session, StorageDatasource source)
        {
            SetNotice($"正在测试「{source.name}」的当前配置…", Muted);
            var result = await session.Client.TestDatasourceAsync(PayloadBuilder.BuildTestDatasourcePayload(source.id), session.Token);
            if (!IsCurrent(session)) return;
            PersistAuthenticatedProfile(session);
            string summary = result.healthy ? "连接测试通过。" : FirstText(result.message, "连接测试未通过，请检查配置。");
            if (result.healthy && result.usableSpaceBytes.HasValue) summary += " 可用 " + PayloadBuilder.FormatBytes(result.usableSpaceBytes) + "。";
            SetNotice($"「{source.name}」：{summary}", result.healthy ? Good : Error);
        }

        private Task ToggleDatasourceAsync(Session session, StorageDatasource source)
        {
            if (source.defaultSource && source.enabled) return Task.CompletedTask;
            string action = source.enabled ? "停用" : "启用";
            return MutateAsync(session, action + "数据源", async () =>
            {
                await session.Client.ToggleDatasourceAsync(source.id, !source.enabled, session.Token);
                return $"已{action}数据源「{source.name}」。";
            });
        }

        private Task DefaultDatasourceAsync(Session session, StorageDatasource source)
        {
            if (source.defaultSource || !source.enabled) return Task.CompletedTask;
            return MutateAsync(session, "设置默认数据源", async () =>
            {
                await session.Client.SetDefaultDatasourceAsync(source.id, session.Token);
                return $"已将「{source.name}」设为默认数据源。";
            });
        }

        private Task DeleteDatasourceAsync(Session session, StorageDatasource source)
        {
            if (source.defaultSource || source.zoneCount != 0 || !Confirm("删除数据源", $"删除「{source.name}」的登记配置？不会清空存储后端。"))
                return Task.CompletedTask;
            return MutateAsync(session, "删除数据源", async () =>
            {
                await session.Client.DeleteDatasourceAsync(source.id, session.Token);
                return $"已删除数据源「{source.name}」。";
            });
        }

        private async Task CreateZoneAsync(Session session)
        {
            if (!session.SourcesFresh) return;
            var eligible = session.Sources.Where(source => source.enabled && !source.readOnly).ToArray();
            if (eligible.Length == 0) return;
            using (var editor = new ZoneCreateDialog(eligible, PreferredSource(eligible)?.id))
            {
                if (editor.ShowDialog(this) != DialogResult.OK || !IsCurrent(session)) return;
                await MutateAsync(session, "新建文件区", async () =>
                {
                    await session.Client.CreateZoneAsync(editor.Payload, session.Token);
                    return "已创建文件区。";
                });
            }
        }

        private async Task ChooseScanSourceAsync(Session session)
        {
            if (!session.SourcesFresh) return;
            var sources = session.Sources.Where(source => source.enabled).ToArray();
            if (sources.Length == 0) return;
            StorageDatasource source = sources.Length == 1 ? sources[0] : PromptScanSource(sources);
            if (source != null && IsCurrent(session)) await ScanImportAsync(session, source);
        }

        private StorageDatasource PreferredSource(StorageDatasource[] sources) =>
            sources.FirstOrDefault(source => source.id == FilterId) ?? sources.FirstOrDefault(source => source.defaultSource) ?? sources.FirstOrDefault();

        private StorageDatasource PromptScanSource(StorageDatasource[] sources)
        {
            using (var form = new Form
            {
                Text = "选择要扫描的数据源", Font = Font, AutoScaleDimensions = new SizeF(96F, 96F), AutoScaleMode = AutoScaleMode.Dpi,
                StartPosition = FormStartPosition.CenterParent, FormBorderStyle = FormBorderStyle.FixedDialog,
                MaximizeBox = false, MinimizeBox = false, ShowInTaskbar = false, ClientSize = new Size(410, 128)
            })
            {
                var body = Table(1, 3);
                body.Padding = new Padding(12);
                body.RowStyles.Add(new RowStyle(SizeType.Absolute, 25));
                body.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
                body.RowStyles.Add(new RowStyle(SizeType.Absolute, 42));
                form.Controls.Add(body);
                var select = new ComboBox { Dock = DockStyle.Fill, DropDownStyle = ComboBoxStyle.DropDownList, AccessibleName = "扫描数据源", DisplayMember = nameof(StorageDatasource.name) };
                select.Items.AddRange(sources);
                select.SelectedItem = PreferredSource(sources);
                var ok = ActionButton("开始扫描");
                var cancel = ActionButton("取消");
                ok.DialogResult = DialogResult.OK;
                cancel.DialogResult = DialogResult.Cancel;
                form.AcceptButton = ok;
                form.CancelButton = cancel;
                body.Controls.Add(Line("选择一个已启用的数据源。"), 0, 0);
                body.Controls.Add(select, 0, 1);
                var footer = Actions(ok, cancel);
                footer.AutoSize = true;
                footer.AutoScroll = false;
                body.Controls.Add(footer, 0, 2);
                _theme.Apply(form);
                return form.ShowDialog(this) == DialogResult.OK ? select.SelectedItem as StorageDatasource : null;
            }
        }

        private async Task ScanImportAsync(Session session, StorageDatasource source)
        {
            if (!source.enabled || !IsCurrent(session)) return;
            SetNotice($"正在扫描「{source.name}」的物理目录或桶…", Muted);
            var entries = await session.Client.ScanZonesAsync(source.id, session.Token);
            if (!IsCurrent(session)) return;
            PersistAuthenticatedProfile(session);
            bool any = entries.Any(item => !item.alreadyImported);
            if (!any)
            {
                SetNotice(entries.Length == 0 ? "没有找到可导入的目录或桶。" : "扫描项均已纳管。", Muted);
                return;
            }
            SetNotice("请选择要纳管的文件区。", Muted);
            using (var editor = new ScanImportZonesDialog(entries))
            {
                if (editor.ShowDialog(this) != DialogResult.OK || !IsCurrent(session))
                {
                    if (IsCurrent(session)) SetNotice("已取消导入。", Muted);
                    return;
                }
                await MutateAsync(session, "导入文件区", async () =>
                {
                    StorageZone[] imported = await session.Client.ImportZonesAsync(source.id, editor.Payload, session.Token);
                    return $"已导入 {PayloadBuilder.FormatCount(imported.Length)} 个文件区。";
                });
            }
        }

        private async Task OpenReplicationAsync(Session session)
        {
            var zone = SelectedZone;
            if (!session.ZonesFresh || !session.SourcesFresh || zone == null || string.IsNullOrEmpty(ZoneId(zone))) return;
            using (var dialog = new ZoneReplicationDialog(session.Client, zone, ZoneId(zone), session.Sources, Font, session.Token))
                dialog.ShowDialog(this);
            if (await RefreshReplicationAsync(session) && IsCurrent(session)) PersistAuthenticatedProfile(session);
        }

        private async Task DeleteZoneAsync(Session session)
        {
            var zone = SelectedZone;
            if (!session.ZonesFresh || zone == null) return;
            using (var editor = new ZoneDeleteDialog(zone))
            {
                if (editor.ShowDialog(this) != DialogResult.OK || !IsCurrent(session)) return;
                bool keep = editor.KeepPhysicalData;
                await MutateAsync(session, keep ? "解除文件区纳管" : "删除文件区", async () =>
                {
                    await session.Client.DeleteZoneAsync(ZoneId(zone), keep, session.Token);
                    return keep ? "已解除文件区纳管，物理数据已保留。" : "已删除文件区及其物理数据。";
                });
            }
        }

        private async Task MutateAsync(Session session, string operation, Func<Task<string>> write)
        {
            if (!IsCurrent(session)) return;
            SetNotice("正在" + operation + "…", Muted);
            string message;
            Color tone;
            try
            {
                message = await write();
                PersistAuthenticatedProfile(session);
                tone = Good;
            }
            catch (Exception ex)
            {
                if (HandleUnauthorized(session, ex) || !IsCurrent(session) || HandleControlOffline(session, ex)) return;
                message = operation + "未确认完成：" + TextOf(ex);
                tone = Error;
            }
            if (!IsCurrent(session)) return;
            // The server may have committed a change before reporting a runtime refresh/transport error.
            bool refreshed = await RefreshAsync(session, preserveNotice: true);
            if (!IsCurrent(session)) return;
            SetNotice(refreshed ? message : message + " 刷新不完整，请查看各区状态。", refreshed || tone == Error ? tone : Warn);
        }

        private bool Confirm(string title, string text) => MessageBox.Show(this, text, title, MessageBoxButtons.YesNo,
            MessageBoxIcon.Warning, MessageBoxDefaultButton.Button2) == DialogResult.Yes;

        private void SetNotice(string text, Color color)
        {
            string profileError = _session?.ProfileSaveError;
            _notice.Text = profileError == null ? text : string.IsNullOrEmpty(text) ? profileError : text + " " + profileError;
            _notice.ToolTipText = _notice.Text;
            _notice.ForeColor = profileError == null || color == Error ? color : Warn;
        }

        private static string TextOf(Exception ex)
        {
            if (ex is OperationCanceledException) return "请求超时或已取消。";
            if (ex is HttpRequestException) return "无法访问 Agent，请检查地址、网络和 TLS 证书。";
            return string.IsNullOrWhiteSpace(ex.Message) ? "操作未完成，请重试。" : ex.Message;
        }

        private static string Present(string value) => string.IsNullOrWhiteSpace(value) ? "—" : value;
        private static string FirstText(params string[] values) => Present(values.FirstOrDefault(value => !string.IsNullOrWhiteSpace(value)));
        private static string ZoneId(StorageZone zone) => string.IsNullOrEmpty(zone.zoneId) ? zone.name : zone.zoneId;
        private static string SourceType(string type)
        {
            switch (type)
            {
                case "FS": return "文件系统";
                case "MINIO": return "对象存储";
                case "LOCAL_ENCRYPTED": return "本地加密";
                case "REMOTE_AGENT": return "远端存储节点";
                case null:
                case "—": return "—";
                default: return "未知类型";
            }
        }
    }
}
