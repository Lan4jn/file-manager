using System;
using System.Collections.Generic;
using System.Drawing;
using System.Globalization;
using System.Linq;
using System.Net.Http;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FileManagerStorageConsole
{
    public sealed class ZoneReplicationDialog : Form
    {
        private const int PageSize = 20;
        private readonly AgentApiClient _client;
        private readonly StorageZone _zone;
        private readonly string _zoneId;
        private readonly StorageDatasource[] _sources;
        private readonly CancellationTokenSource _lifetime;
        private readonly DataGridView _replicas = Grid("备副本列表");
        private readonly DataGridView _tasks = Grid("复制队列列表");
        private readonly Label _replicaCount = Status("备副本读取状态");
        private readonly Label _pageInfo = Status("复制队列页码");
        private readonly Label _feedback = Status("容灾操作结果");
        private readonly ComboBox _status = Choice("复制任务状态筛选", 170);
        private readonly Button _add = Button("新增(&N)");
        private readonly Button _edit = Button("编辑(&E)");
        private readonly Button _remove = Button("移除(&D)");
        private readonly Button _reconcile = Button("对账与自愈(&C)");
        private readonly Button _recover = Button("从备节点恢复主节点(&R)...");
        private readonly Button _refreshReplicas = Button("刷新(&F)");
        private readonly Button _previous = Button("上一页(&P)");
        private readonly Button _next = Button("下一页(&N)");
        private readonly Button _refreshTasks = Button("刷新(&F)");
        private readonly Button _retry = Button("重试全部死信(&T)");
        private bool _busy;
        private bool _maintenanceInFlight;
        private TaskCompletionSource<bool> _closeDecision;
        private bool _closed;
        private bool _replicasFresh;
        private int _page;
        private int _totalPages;

        public ZoneReplicationDialog(AgentApiClient client, StorageZone zone, string zoneId, StorageDatasource[] sources,
            Font font, CancellationToken cancellationToken)
        {
            _client = client;
            _zone = zone;
            _zoneId = zoneId;
            _sources = sources;
            _lifetime = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
            AutoScaleDimensions = new SizeF(96F, 96F);
            AutoScaleMode = AutoScaleMode.Dpi;
            Font = font;
            Text = "副本与容灾 · " + ZoneName;
            StartPosition = FormStartPosition.CenterParent;
            ShowInTaskbar = false;
            MinimizeBox = false;
            ClientSize = new Size(1050, 560);
            MinimumSize = new Size(670, 420);

            var root = MakeLayout(SizeType.AutoSize, SizeType.Percent, SizeType.AutoSize);
            root.Controls.Add(LabelFor($"文件区：{ZoneName}　主节点：{SourceName(_zone.datasourceId)} / {Present(_zone.physicalName)}"), 0, 0);
            var tabs = new ConsoleTabControl
            {
                Dock = DockStyle.Fill, Margin = Padding.Empty, AccessibleName = "容灾功能",
                SizeMode = TabSizeMode.Fixed, ItemSize = new Size(92, 25)
            };
            root.Controls.Add(tabs, 0, 1);
            var replicaTab = new TabPage("备副本");
            var taskTab = new TabPage("复制队列");
            tabs.TabPages.AddRange(new[] { replicaTab, taskTab });

            AddTabLayout(replicaTab, Bar(_add, _edit, _remove, _refreshReplicas, _reconcile, _recover), _replicas, _replicaCount);
            ConsoleTheme.SetButtonRole(_add, ConsoleButtonRole.Primary);
            ConsoleTheme.SetButtonRole(_recover, ConsoleButtonRole.Danger);
            _recover.AccessibleDescription = "从选择的备副本写入主文件区。操作前须确认。";
            Columns(_replicas, ("副本数据源", 134), ("物理名称", 158), ("同步模式", 104), ("优先级", 66), ("启用状态", 74),
                ("最后同步", 164), ("最后校验", 164), ("最近错误", 182), ("副本 ID", 170), ("文件区 ID", 170),
                ("数据源 ID", 170), ("数据源类型", 120), ("创建时间", 164), ("更新时间", 164));
            MonoColumns(_replicas, 1, 3, 5, 6, 8, 9, 10, 11, 12, 13);

            _status.Items.AddRange(new[] { new Option(null, "全部状态"), new Option("PENDING", "待处理"), new Option("RUNNING", "运行中"),
                new Option("COMPLETED", "已完成"), new Option("FAILED", "失败待重试"), new Option("DEAD", "死信") });
            _status.SelectedIndex = 0;
            AddTabLayout(taskTab, Bar(LabelFor("状态筛选(&S)："), _status, _previous, _next, _refreshTasks, _retry), _tasks, _pageInfo);
            Columns(_tasks, ("状态", 94), ("操作", 78), ("对象键", 172), ("目标键", 142), ("重试 / 上限", 82),
                ("下次重试", 164), ("最近错误", 178), ("大小（字节）", 102), ("预期 SHA-256", 220),
                ("任务 ID", 170), ("副本 ID", 170), ("文件区 ID", 170), ("创建时间", 164), ("更新时间", 164));
            MonoColumns(_tasks, 1, 2, 3, 4, 5, 7, 8, 9, 10, 11, 12, 13);

            root.Controls.Add(_feedback, 0, 2);
            var close = Button("关闭");
            close.DialogResult = DialogResult.Cancel;
            ZoneDialogLayout.Mount(this, root, ZoneDialogLayout.Footer(null, close));
            CancelButton = close;

            _replicas.CurrentCellChanged += (_, __) => UpdateAvailability();
            _status.SelectedIndexChanged += async (_, __) => await RunAsync("读取复制队列", token => LoadTasksAsync(0, token));
            _previous.Click += async (_, __) => await RunAsync("读取上一页", token => LoadTasksAsync(_page - 1, token));
            _next.Click += async (_, __) => await RunAsync("读取下一页", token => LoadTasksAsync(_page + 1, token));
            _refreshTasks.Click += async (_, __) => await RunAsync("刷新复制队列", token => LoadTasksAsync(_page, token));
            _refreshReplicas.Click += async (_, __) => await RunAsync("刷新备副本", LoadReplicasAsync);
            _add.Click += async (_, __) => await EditReplicaAsync(null);
            _edit.Click += async (_, __) => await EditReplicaAsync(SelectedReplica);
            _remove.Click += async (_, __) => await RemoveReplicaAsync();
            _reconcile.Click += async (_, __) => await ReconcileAsync();
            _recover.Click += async (_, __) => await RecoverAsync();
            _retry.Click += async (_, __) => await RetryAsync();
            Shown += async (_, __) => await RunAsync("读取容灾信息", ReloadAsync);
            UpdateAvailability();
            ConsoleTheme.ApplyDialog(this);
        }

        private bool IsLive => !_closed && !IsDisposed && !Disposing;
        private string ZoneName => string.IsNullOrWhiteSpace(_zone.displayName) ? Present(_zone.physicalName) : _zone.displayName;
        private AgentReplica SelectedReplica => _replicas.CurrentRow?.Tag as AgentReplica;
        private bool PrimaryReadOnly => _zone.readOnly || _sources.Any(source => source.id == _zone.datasourceId && source.readOnly);
        private StorageDatasource[] AvailableSources(AgentReplica editing) => _sources.Where(source =>
            source.id != _zone.datasourceId && !source.readOnly && (source.enabled || source.id == editing?.replicaDatasourceId) &&
            !_replicas.Rows.Cast<DataGridViewRow>().Any(row => row.Tag is AgentReplica replica &&
                replica.id != editing?.id && replica.replicaDatasourceId == source.id)).ToArray();

        private void UpdateAvailability()
        {
            if (!IsLive) return;
            var replica = SelectedReplica;
            _add.Enabled = !_busy && _replicasFresh && AvailableSources(null).Length > 0;
            _edit.Enabled = !_busy && _replicasFresh && replica != null && AvailableSources(replica).Length > 0;
            _remove.Enabled = !_busy && _replicasFresh && replica != null;
            _reconcile.Enabled = !_busy && _replicasFresh;
            _recover.Enabled = !_busy && _replicasFresh && replica?.enabled == true && !PrimaryReadOnly &&
                _sources.Any(source => source.id == replica.replicaDatasourceId && source.id != _zone.datasourceId && source.enabled);
            _refreshReplicas.Enabled = _status.Enabled = _refreshTasks.Enabled = _retry.Enabled = !_busy;
            _previous.Enabled = !_busy && _page > 0;
            _next.Enabled = !_busy && _page < _totalPages - 1;
            UseWaitCursor = _busy;
        }

        private async Task RunAsync(string operation, Func<CancellationToken, Task> action)
        {
            if (_busy || !IsLive || _lifetime.IsCancellationRequested) return;
            _busy = true;
            UpdateAvailability();
            SetFeedback("正在" + operation + "…");
            try
            {
                await action(_lifetime.Token);
                if (IsLive && _feedback.Text == "正在" + operation + "…") SetFeedback("");
            }
            catch (OperationCanceledException)
            {
                if (IsLive) SetFeedback(operation + "超时或已取消；已发送的操作可能仍在主机执行。", true);
            }
            catch (HttpRequestException)
            {
                if (IsLive) SetFeedback(operation + "失败：无法访问 Agent，请检查网络和 TLS。", true);
            }
            catch (Exception ex)
            {
                if (IsLive) SetFeedback(operation + "失败：" + ex.Message, true);
            }
            finally
            {
                _busy = false;
                UpdateAvailability();
            }
        }

        private async Task<T> AwaitMaintenanceAsync<T>(Func<Task<T>> request)
        {
            _maintenanceInFlight = true;
            try { return await request(); }
            finally
            {
                var decision = _closeDecision;
                if (decision != null) await decision.Task;
                _maintenanceInFlight = false;
            }
        }

        private async Task RefreshAfterWriteAsync(string summary, Func<CancellationToken, Task> refresh,
            CancellationToken token, bool hasFailures = false)
        {
            if (!IsLive) return;
            SetFeedback(summary, hasFailures);
            try { await refresh(token); }
            catch (Exception)
            {
                if (IsLive) SetFeedback(summary + " 仅列表刷新失败，请点击刷新，无需重复提交。", true);
            }
        }

        private Task ReloadAsync(CancellationToken token) => Task.WhenAll(LoadReplicasAsync(token), LoadTasksAsync(_page, token));

        private async Task LoadReplicasAsync(CancellationToken token)
        {
            _replicasFresh = false;
            _replicaCount.Text = "尚未取得最新备副本列表。";
            var selected = SelectedReplica?.id;
            var list = await _client.GetReplicasAsync(_zoneId, token);
            if (!IsLive) return;
            _replicas.Rows.Clear();
            DataGridViewRow selectedRow = null;
            foreach (var replica in list)
            {
                int index = _replicas.Rows.Add(string.IsNullOrWhiteSpace(replica.replicaDatasourceName)
                    ? SourceName(replica.replicaDatasourceId) : replica.replicaDatasourceName, Present(replica.replicaPhysicalName),
                    ModeCaption(replica.syncMode), replica.priority, replica.enabled ? "启用" : "停用", Date(replica.lastSyncedAt),
                    Date(replica.lastVerifiedAt), Present(replica.lastError), replica.id, replica.zoneId, replica.replicaDatasourceId,
                    Present(replica.replicaDatasourceType), Date(replica.createTime), Date(replica.updateTime));
                var row = _replicas.Rows[index];
                row.Tag = replica;
                row.Cells[7].ToolTipText = replica.lastError;
                CopyCellToolTips(row, 1, 5, 6, 12, 13);
                if (replica.id == selected) selectedRow = row;
            }
            if (selectedRow != null) _replicas.CurrentCell = selectedRow.Cells[0];
            _replicasFresh = true;
            string availability = AvailableSources(null).Length == 0 ? "　没有可用于新增的可写数据源。" : "";
            _replicaCount.Text = $"共 {list.Length:N0} 个备副本。可横向滚动查看其余字段。" + availability;
        }

        private async Task LoadTasksAsync(int index, CancellationToken token)
        {
            _page = Math.Max(0, index);
            _totalPages = 0;
            _tasks.Rows.Clear();
            _pageInfo.Text = "尚未取得所选状态的最新任务。";
            string status = (_status.SelectedItem as Option)?.Value;
            var result = await _client.GetReplicationTasksAsync(_zoneId, status, _page, PageSize, token);
            if (!IsLive) return;
            if (_page > 0 && _page >= result.totalPages)
            {
                int last = Math.Max(0, result.totalPages - 1);
                result = await _client.GetReplicationTasksAsync(_zoneId, status, last, PageSize, token);
                if (!IsLive) return;
            }
            _page = result.page;
            _totalPages = result.totalPages;
            foreach (var task in result.items)
            {
                int row = _tasks.Rows.Add(TaskStatus(task.status), Present(task.operation), task.objectKey, Present(task.targetKey),
                    $"{task.retryCount} / {task.maxRetries}", Date(task.nextRetryAt), Present(task.lastError),
                    task.expectedSize?.ToString("N0", CultureInfo.CurrentCulture) ?? "—", Present(task.expectedSha256),
                    task.id, task.replicaId, task.zoneId, Date(task.createTime), Date(task.updateTime));
                _tasks.Rows[row].Cells[6].ToolTipText = task.lastError;
                CopyCellToolTips(_tasks.Rows[row], 2, 3, 5, 8, 12, 13);
            }
            _pageInfo.Text = _totalPages == 0 ? "没有符合条件的任务。" : $"第 {_page + 1:N0} / {_totalPages:N0} 页 · 共 {result.total:N0} 项";
        }

        private async Task EditReplicaAsync(AgentReplica replica)
        {
            var sources = AvailableSources(replica);
            if (sources.Length == 0) return;
            using (var form = CreateModal(replica == null ? "新增备副本" : "编辑备副本", 586, 250))
            {
                var root = MakeLayout(SizeType.AutoSize, SizeType.Percent);
                root.Controls.Add(LabelFor("备副本必须使用与主文件区不同的数据源，且数据源不可为只读。"), 0, 0);
                var fields = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 2, AutoScroll = true };
                fields.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
                fields.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100F));
                root.Controls.Add(fields, 0, 1);
                var source = Choice("副本数据源");
                source.Items.AddRange(sources.Select(item => new Option(item.id,
                    Present(item.name) + " · " + item.id + (item.enabled ? "" : "（停用）"))).ToArray());
                source.SelectedIndex = Array.FindIndex(sources, item => item.id == replica?.replicaDatasourceId);
                if (source.SelectedIndex < 0) source.SelectedIndex = 0;
                var physical = new TextBox { Dock = DockStyle.Fill, MaxLength = 255, AccessibleName = "副本物理名称",
                    Text = replica?.replicaPhysicalName ?? "" };
                string initialPhysical = physical.Text;
                var mode = Choice("同步模式");
                mode.Items.AddRange(new[] { new Option("ASYNC", "异步 (ASYNC)"), new Option("SYNC", "同步 (SYNC)") });
                mode.SelectedIndex = replica?.syncMode == "SYNC" ? 1 : 0;
                var priority = new NumericUpDown { Dock = DockStyle.Fill, Minimum = 0, Maximum = int.MaxValue,
                    AccessibleName = "优先级", Value = replica?.priority ?? 0 };
                var enabled = new CheckBox { Text = "启用备副本(&A)", AutoSize = true, Checked = replica?.enabled ?? true,
                    AccessibleName = "启用备副本" };
                void UpdateEnabled()
                {
                    enabled.Enabled = sources[source.SelectedIndex].enabled;
                    if (!enabled.Enabled) enabled.Checked = false;
                }
                source.SelectedIndexChanged += (_, __) => UpdateEnabled();
                UpdateEnabled();
                Field(fields, "副本数据源(&S)", source);
                Field(fields, "副本物理名称(&P)", physical);
                Field(fields, "同步模式(&M)", mode);
                Field(fields, "优先级(&U)", priority);
                Field(fields, null, enabled);
                ConsoleTheme.SetControlRole(physical, ConsoleControlRole.Mono);
                ConsoleTheme.SetControlRole(priority, ConsoleControlRole.Mono);
                var save = Button("保存(&V)");
                ZoneDialogLayout.Mount(form, root, ZoneDialogLayout.Buttons(form, save));
                ConsoleTheme.ApplyDialog(form);
                Dictionary<string, object> payload = null;
                save.Click += (_, __) =>
                {
                    var selected = (Option)source.SelectedItem;
                    var physicalName = replica != null && physical.Text == initialPhysical ? replica.replicaPhysicalName : physical.Text;
                    try
                    {
                        payload = PayloadBuilder.BuildReplicaPayload(selected.Value, physicalName, ((Option)mode.SelectedItem).Value,
                            (int)priority.Value, enabled.Checked);
                    }
                    catch (ArgumentException ex)
                    {
                        MessageBox.Show(form, ex.Message, "请核对副本配置", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                        physical.Focus();
                        return;
                    }
                    if (replica != null && ((string)payload["replicaDatasourceId"] != replica.replicaDatasourceId ||
                        (string)payload["replicaPhysicalName"] != replica.replicaPhysicalName) &&
                        MessageBox.Show(form, "更换副本位置会清除此副本的复制任务和历史同步信息，但不会清除旧位置的物理数据。继续保存？",
                            "确认更换副本位置", MessageBoxButtons.YesNo, MessageBoxIcon.Warning, MessageBoxDefaultButton.Button2) != DialogResult.Yes) return;
                    form.DialogResult = DialogResult.OK;
                };
                if (form.ShowDialog(this) != DialogResult.OK) return;
                await RunAsync("保存备副本", async token =>
                {
                    if (replica == null) await _client.CreateReplicaAsync(_zoneId, payload, token);
                    else await _client.UpdateReplicaAsync(_zoneId, replica.id, payload, token);
                    await RefreshAfterWriteAsync("已保存备副本。", ReloadAsync, token);
                });
            }
        }

        private Task RemoveReplicaAsync()
        {
            var replica = SelectedReplica;
            if (replica == null || !Confirm("移除备副本", $"移除「{SourceName(replica.replicaDatasourceId)} / {replica.replicaPhysicalName}」？\n此操作会清除该副本的复制任务，但不会删除物理数据。"))
                return Task.CompletedTask;
            return RunAsync("移除备副本", async token =>
            {
                await _client.DeleteReplicaAsync(_zoneId, replica.id, token);
                await RefreshAfterWriteAsync("已移除备副本，物理数据已保留。", ReloadAsync, token);
            });
        }

        private Task ReconcileAsync()
        {
            if (!Confirm("确认对账与自愈", $"对账以「{ZoneName}」主文件区为准，会将缺失或不一致的对象加入修复队列，备副本独有的对象可能被清理。\n\n" +
                "若主文件区数据已损坏或丢失（包括意外变空），请先从备节点恢复主节点，不要先对账。\n\n是否继续对账？"))
                return Task.CompletedTask;

            return RunAsync("对账与自愈", async token =>
            {
                var report = await AwaitMaintenanceAsync(() => _client.ReconcileZoneAsync(_zoneId, token));
                if (!IsLive) return;
                var summary = $"检查副本 {report.checkedReplicaCount:N0} 个，比较对象 {report.comparedObjectCount:N0} 个；" +
                    $"已入队修复 {report.repairTasksQueued:N0} 项、删除 {report.deleteTasksQueued:N0} 项，失败 {report.failures.Length:N0} 项。";
                var details = new StringBuilder().AppendLine("文件区 ID：" + report.zoneId).AppendLine(summary);
                foreach (var failure in report.failures)
                    details.AppendLine().AppendLine("副本 ID：" + Present(failure.replicaId)).AppendLine("对象键：" + Present(failure.objectKey))
                        .AppendLine("错误：" + Present(failure.message));
                ShowReport("对账与自愈报告", summary, details.ToString(), report.failures.Length != 0);
                await RefreshAfterWriteAsync(summary, ReloadAsync, token, report.failures.Length != 0);
            });
        }

        private Task RecoverAsync()
        {
            var replica = SelectedReplica;
            if (replica == null) return Task.CompletedTask;
            string expectedDatasourceId = replica.replicaDatasourceId;
            string expectedPhysicalName = replica.replicaPhysicalName;
            if (!ConfirmRecovery(expectedDatasourceId, expectedPhysicalName, out bool verifySha256)) return Task.CompletedTask;
            return RunAsync("从备节点恢复主节点", async token =>
            {
                var report = await AwaitMaintenanceAsync(() => _client.RecoverZoneAsync(_zoneId, replica.id, verifySha256,
                    expectedDatasourceId: expectedDatasourceId, expectedPhysicalName: expectedPhysicalName, cancellationToken: token));
                if (!IsLive) return;
                var summary = $"恢复成功 {report.successCount:N0}，跳过 {report.skippedCount:N0}，失败 {report.failures.Length:N0}。";
                var details = new StringBuilder().AppendLine("源（备副本）：" + SourceName(expectedDatasourceId) + " / " + expectedPhysicalName)
                    .AppendLine("目标（主文件区）：" + SourceName(_zone.datasourceId) + " / " + _zone.physicalName)
                    .AppendLine("文件区 ID：" + report.zoneId).AppendLine("副本 ID：" + report.replicaId)
                    .AppendLine("SHA-256 校验：" + (verifySha256 ? "启用" : "未启用"))
                    .AppendLine(summary).AppendLine($"复制字节数：{report.bytesCopied:N0}");
                foreach (var failure in report.failures)
                    details.AppendLine().AppendLine("对象键：" + Present(failure.objectKey)).AppendLine("错误：" + Present(failure.message));
                ShowReport("主节点恢复报告", summary, details.ToString(), report.failures.Length != 0);
                await RefreshAfterWriteAsync(summary, ReloadAsync, token, report.failures.Length != 0);
            });
        }

        private bool ConfirmRecovery(string datasourceId, string physicalName, out bool verifySha256)
        {
            using (var form = CreateModal("警告：将备副本写入主节点", 652, 222))
            {
                var body = new Panel { Dock = DockStyle.Fill, AutoScroll = true };
                var details = MakeLayout(SizeType.AutoSize, SizeType.AutoSize);
                details.Dock = DockStyle.Top;
                details.AutoSize = true;
                details.AutoSizeMode = AutoSizeMode.GrowAndShrink;
                body.Controls.Add(details);
                var warning = MakeLayout(SizeType.AutoSize, SizeType.AutoSize, SizeType.AutoSize, SizeType.AutoSize);
                warning.AutoSize = true;
                warning.Margin = Padding.Empty;
                warning.Padding = new Padding(8);
                warning.AccessibleName = "备到主恢复警告";
                ConsoleTheme.SetControlRole(warning, ConsoleControlRole.WarningSurface);
                var direction = LabelFor("危险操作 · 恢复方向：备 → 主");
                ConsoleTheme.SetControlRole(direction, ConsoleControlRole.Danger);
                warning.Controls.Add(direction, 0, 0);
                var effect = LabelFor("此操作将往主文件区写入数据，不会覆盖已有冲突对象。");
                ConsoleTheme.SetControlRole(effect, ConsoleControlRole.Danger);
                warning.Controls.Add(effect, 0, 1);
                var source = LabelFor($"来源（备副本）：{SourceName(datasourceId)} / {physicalName}");
                var target = LabelFor($"目标（主文件区）：{SourceName(_zone.datasourceId)} / {_zone.physicalName}");
                warning.Controls.Add(source, 0, 2);
                warning.Controls.Add(target, 0, 3);
                details.Controls.Add(warning, 0, 0);

                void FitWarningText()
                {
                    int width = Math.Max(1, body.ClientSize.Width - body.Padding.Horizontal - warning.Padding.Horizontal
                        - direction.Margin.Horizontal - SystemInformation.VerticalScrollBarWidth);
                    foreach (Control label in warning.Controls) label.MaximumSize = new Size(width, 0);
                }
                body.SizeChanged += (_, __) => FitWarningText();

                var verify = new CheckBox { Text = "执行 SHA-256 内容校验（建议，可能耗时更长）(&H)", AutoSize = true,
                    AccessibleName = "执行 SHA-256 内容校验", Checked = true, Anchor = AnchorStyles.Left | AnchorStyles.Top,
                    Margin = new Padding(0, 8, 0, 0) };
                details.Controls.Add(verify, 0, 1);
                var start = Button("确认恢复主节点(&R)");
                start.DialogResult = DialogResult.OK;
                ZoneDialogLayout.Mount(form, body, ZoneDialogLayout.Buttons(form, start));
                FitWarningText();
                ConsoleTheme.SetButtonRole(start, ConsoleButtonRole.Danger);
                ConsoleTheme.ApplyDialog(form);
                form.AcceptButton = form.CancelButton;
                form.ActiveControl = form.CancelButton as Control;
                bool accepted = form.ShowDialog(this) == DialogResult.OK;
                verifySha256 = verify.Checked;
                return accepted;
            }
        }

        private Task RetryAsync()
        {
            if (!Confirm("重试死信", "将此文件区的全部死信任务重置为待处理？不受当前状态筛选影响。")) return Task.CompletedTask;
            return RunAsync("重试死信", async token =>
            {
                var report = await _client.RetryDeadReplicationTasksAsync(_zoneId, token);
                await RefreshAfterWriteAsync($"已重新入队 {report.retriedCount:N0} 个死信任务。", ct => LoadTasksAsync(0, ct), token);
            });
        }

        private void ShowReport(string title, string summary, string details, bool hasFailures)
        {
            using (var form = CreateModal(title, 750, 438))
            {
                var body = MakeLayout(SizeType.AutoSize, SizeType.Percent);
                var banner = LabelFor(summary + " 可选中并复制完整报告。");
                if (hasFailures) ConsoleTheme.SetControlRole(banner, ConsoleControlRole.Danger);
                body.Controls.Add(banner, 0, 0);
                var report = new TextBox { AccessibleName = title + "详情", Dock = DockStyle.Fill, Multiline = true,
                    ReadOnly = true, ScrollBars = ScrollBars.Both, WordWrap = false, Text = details };
                ConsoleTheme.SetControlRole(report, ConsoleControlRole.Mono);
                body.Controls.Add(report, 0, 1);
                var close = Button("关闭");
                close.DialogResult = DialogResult.Cancel;
                form.CancelButton = close;
                ZoneDialogLayout.Mount(form, body, ZoneDialogLayout.Footer(null, close));
                ConsoleTheme.ApplyDialog(form);
                form.ShowDialog(this);
            }
        }

        protected override void OnLoad(EventArgs e)
        {
            base.OnLoad(e);
            FitWorkingArea(this);
        }

        private static void FitWorkingArea(Form form)
        {
            Rectangle work = Screen.FromControl(form).WorkingArea;
            form.MinimumSize = new Size(Math.Min(form.MinimumSize.Width, work.Width), Math.Min(form.MinimumSize.Height, work.Height));
            int width = Math.Min(form.Width, work.Width);
            int height = Math.Min(form.Height, work.Height);
            int left = Math.Max(work.Left, Math.Min(form.Left, work.Right - width));
            int top = Math.Max(work.Top, Math.Min(form.Top, work.Bottom - height));
            form.Bounds = new Rectangle(left, top, width, height);
        }

        protected override void OnFormClosing(FormClosingEventArgs e)
        {
            base.OnFormClosing(e);
            if (e.Cancel || !_maintenanceInFlight || (e.CloseReason != CloseReason.None && e.CloseReason != CloseReason.UserClosing)) return;
            if (_closeDecision != null)
            {
                e.Cancel = true;
                return;
            }
            var decision = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
            _closeDecision = decision;
            try
            {
                e.Cancel = !Confirm("维护请求尚未返回", "关闭窗口后，已提交的对账或恢复可能仍在主机运行，本次报告将不会显示。仍要关闭吗？");
            }
            finally
            {
                _closeDecision = null;
                decision.SetResult(true);
            }
        }

        protected override void OnFormClosed(FormClosedEventArgs e)
        {
            _closed = true;
            _lifetime.Cancel();
            base.OnFormClosed(e);
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing && !IsDisposed) _lifetime.Dispose();
            base.Dispose(disposing);
        }

        private void SetFeedback(string text, bool error = false)
        {
            _feedback.Text = text;
            ZoneDialogLayout.SetStatusStyle(_feedback, error);
            _feedback.AccessibleDescription = text;
        }

        private bool Confirm(string title, string text) => MessageBox.Show(this, text, title, MessageBoxButtons.YesNo,
            MessageBoxIcon.Warning, MessageBoxDefaultButton.Button2) == DialogResult.Yes;

        private string SourceName(string id) => Present(_sources.FirstOrDefault(source => source.id == id)?.name ?? id);
        private static string Present(string value) => string.IsNullOrWhiteSpace(value) ? "—" : value;
        private static string Date(long? value) => value.HasValue && value.Value > 0 && value.Value <= 253402300799999L
            ? DateTimeOffset.FromUnixTimeMilliseconds(value.Value).ToLocalTime().ToString("yyyy-MM-dd HH:mm:ss", CultureInfo.InvariantCulture) : "—";
        private static string ModeCaption(string value) => value == "ASYNC" ? "异步 (ASYNC)" : value == "SYNC" ? "同步 (SYNC)" : Present(value);
        private string TaskStatus(string value) => _status.Items.Cast<Option>().FirstOrDefault(item => item.Value == value)?.ToString() ?? Present(value);

        private sealed class Option
        {
            private readonly string _caption;
            public string Value { get; }
            public Option(string value, string caption) { Value = value; _caption = caption; }
            public override string ToString() => _caption;
        }

        private Form CreateModal(string title, int width, int height)
        {
            var form = new Form
            {
                AutoScaleDimensions = new SizeF(96F, 96F), AutoScaleMode = AutoScaleMode.Dpi, Font = Font,
                StartPosition = FormStartPosition.CenterParent, Text = title, ShowInTaskbar = false,
                MinimizeBox = false, MaximizeBox = false, ClientSize = new Size(width, height)
            };
            form.Load += (_, __) => FitWorkingArea(form);
            return form;
        }

        private static void Field(TableLayoutPanel table, string caption, Control field)
        {
            int row = table.RowCount++;
            table.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            if (caption != null) table.Controls.Add(LabelFor(caption), 0, row);
            table.Controls.Add(field, 1, row);
        }

        private static void AddTabLayout(TabPage tab, Control bar, DataGridView grid, Label status)
        {
            var body = MakeLayout(SizeType.AutoSize, SizeType.Percent, SizeType.AutoSize);
            body.Padding = new Padding(6);
            tab.Controls.Add(body);
            body.Controls.Add(bar, 0, 0);
            body.Controls.Add(grid, 0, 1);
            ConsoleTheme.SetControlRole(status, ConsoleControlRole.Muted);
            body.Controls.Add(status, 0, 2);
        }

        private static TableLayoutPanel MakeLayout(params SizeType[] rows)
        {
            var panel = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 1, RowCount = rows.Length };
            panel.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100F));
            foreach (var size in rows) panel.RowStyles.Add(new RowStyle(size, size == SizeType.Percent ? 100F : 0F));
            return panel;
        }

        private static FlowLayoutPanel Bar(params Control[] controls)
        {
            var bar = new FlowLayoutPanel { Dock = DockStyle.Fill, AutoSize = true, WrapContents = true, Margin = Padding.Empty };
            bar.Controls.AddRange(controls);
            return bar;
        }

        private static Button Button(string text) => new ConsoleButton { Text = text, AutoSize = true, MinimumSize = new Size(0, 24),
            Padding = new Padding(6, 0, 6, 0), Margin = new Padding(0, 0, 4, 4) };
        private static Label LabelFor(string text) => new Label { Text = text, AutoSize = true, Dock = DockStyle.Fill, Margin = new Padding(0, 3, 3, 4) };
        private static Label Status(string name) => new Label { AccessibleName = name, Dock = DockStyle.Fill, AutoSize = true, Margin = new Padding(0, 4, 0, 0) };
        private static ComboBox Choice(string name, int width = 0) => new ComboBox { AccessibleName = name,
            Dock = width == 0 ? DockStyle.Fill : DockStyle.None, Width = width == 0 ? 120 : width, DropDownStyle = ComboBoxStyle.DropDownList };
        private static DataGridView Grid(string name) => new DataGridView
        {
            AccessibleName = name, Dock = DockStyle.Fill, ReadOnly = true, MultiSelect = false,
            AllowUserToAddRows = false, AllowUserToDeleteRows = false, AllowUserToResizeRows = false,
            RowHeadersVisible = false, StandardTab = true, SelectionMode = DataGridViewSelectionMode.FullRowSelect,
            Margin = Padding.Empty
        };

        private static void MonoColumns(DataGridView grid, params int[] indices)
        {
            foreach (int index in indices) grid.Columns[index].DefaultCellStyle.Font = ConsoleTheme.MonoFont;
        }

        private static void CopyCellToolTips(DataGridViewRow row, params int[] indices)
        {
            foreach (int index in indices) row.Cells[index].ToolTipText = row.Cells[index].Value as string;
        }

        private static void Columns(DataGridView grid, params (string Caption, int Width)[] columns)
        {
            foreach (var column in columns)
                grid.Columns.Add(new DataGridViewTextBoxColumn { HeaderText = column.Caption, Width = column.Width,
                    SortMode = DataGridViewColumnSortMode.NotSortable });
        }
    }
}
