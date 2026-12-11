using System;
using System.Collections.Generic;
using System.Drawing;
using System.Net;
using System.Net.Http;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FileManagerStorageConsole
{
    public sealed class RemoteDirectoryDialog : Form
    {
        private sealed class DirectoryNode
        {
            public readonly string Path;
            public readonly bool? Readable;
            public readonly bool? Writable;
            public readonly bool Hidden;
            public DirectoryBrowse Listing;

            public DirectoryNode(string path, bool? readable = null, bool? writable = null, bool hidden = false)
            {
                Path = path;
                Readable = readable;
                Writable = writable;
                Hidden = hidden;
            }

            public string ActualPath => Listing?.currentPath ?? Path;
        }

        private readonly AgentApiClient _client;
        private readonly string _startPath;
        private readonly TreeNode _server = new TreeNode("服务器根目录") { Tag = new DirectoryNode(null) };
        private readonly TreeView _tree = new TreeView { Dock = DockStyle.Fill, HideSelection = false, ShowNodeToolTips = true,
            AccessibleName = "服务器目录树", BorderStyle = BorderStyle.FixedSingle, Margin = Padding.Empty };
        private readonly TextBox _path = new TextBox { Dock = DockStyle.Fill, ReadOnly = true, AccessibleName = "所选服务器目录路径" };
        private readonly Label _status = new Label { Dock = DockStyle.Fill, TextAlign = ContentAlignment.MiddleLeft, AccessibleName = "目录状态" };
        private readonly Button _up = NewButton("上一级(&U)");
        private readonly Button _refresh = NewButton("刷新(&R)");
        private readonly Button _accept = NewButton("使用所选目录(&S)");
        private bool _busy;
        private bool _closed;
        private CancellationTokenSource _browseCancellation;
        private string _selectedPath;

        public string SelectedPath => _selectedPath;

        public RemoteDirectoryDialog(AgentApiClient client, string startPath = null)
        {
            _client = client ?? throw new ArgumentNullException(nameof(client));
            _startPath = string.IsNullOrEmpty(startPath) ? null : startPath;
            SuspendLayout();
            AutoScaleDimensions = new SizeF(96F, 96F);
            AutoScaleMode = AutoScaleMode.Dpi;
            Font = ConsoleTheme.UiFont;
            Text = "选择服务器目录";
            StartPosition = FormStartPosition.CenterParent;
            ShowInTaskbar = false;
            MinimizeBox = false;
            MaximizeBox = false;
            ClientSize = new Size(630, 490);
            MinimumSize = new Size(510, 360);

            var layout = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 4 };
            layout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100F));
            layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            layout.RowStyles.Add(new RowStyle(SizeType.Percent, 100F));
            layout.RowStyles.Add(new RowStyle(SizeType.Absolute, 36F));
            var hint = new Label { AutoSize = true, Text = "浏览 Agent 所在服务器；展开或双击目录可读取下一级。",
                Margin = new Padding(0, 0, 0, 6) };
            ConsoleTheme.SetControlRole(hint, ConsoleControlRole.Muted);
            ConsoleTheme.SetControlRole(_path, ConsoleControlRole.Mono);
            _path.Margin = new Padding(0, 0, 0, 6);
            layout.Controls.Add(hint, 0, 0);
            layout.Controls.Add(_path, 0, 1);
            layout.Controls.Add(_tree, 0, 2);
            layout.Controls.Add(_status, 0, 3);

            var cancel = NewButton("取消");
            cancel.DialogResult = DialogResult.Cancel;
            ConsoleTheme.SetButtonRole(_accept, ConsoleButtonRole.Primary);
            ZoneDialogLayout.Mount(this, layout, ZoneDialogLayout.Footer(new[] { _up, _refresh }, _accept, cancel));
            AcceptButton = _accept;
            CancelButton = cancel;

            _tree.Nodes.Add(_server);
            _tree.SelectedNode = _server;
            _tree.AfterSelect += (_, __) => { if (!_busy) ShowSelection(); };
            _tree.BeforeSelect += (_, e) => { if (!(e.Node.Tag is DirectoryNode)) e.Cancel = true; };
            _tree.BeforeExpand += OnBeforeExpand;
            _tree.NodeMouseDoubleClick += async (_, e) =>
            {
                if (e.Button == MouseButtons.Left && e.Node.Tag is DirectoryNode node && node.Readable != false)
                    await RunBrowseAsync(() => OpenNodeAsync(e.Node, select: true));
            };
            _up.Click += async (_, __) => await RunBrowseAsync(GoUpAsync);
            _refresh.Click += async (_, __) => await RunBrowseAsync(() => OpenNodeAsync(_tree.SelectedNode ?? _server, select: true, refresh: true));
            _accept.Click += async (_, __) => await RunBrowseAsync(AcceptSelectionAsync);
            Shown += async (_, __) => await RunBrowseAsync(InitializeAsync);
            ShowSelection();
            ActiveControl = _tree;
            ConsoleTheme.ApplyDialog(this);
            ResumeLayout(true);
        }

        private async Task InitializeAsync()
        {
            await OpenNodeAsync(_server, select: true);
            if (!IsLive || _startPath == null) return;
            try
            {
                await NavigateToPathAsync(_startPath);
            }
            catch (AgentApiException ex) when (IsMissingDirectory(ex))
            {
                if (!IsLive) return;
                _tree.SelectedNode = _server;
                SetStatus("原目录不存在或不可浏览，已返回服务器根目录。", true);
            }
            catch (InvalidOperationException)
            {
                if (!IsLive) return;
                _tree.SelectedNode = _server;
                SetStatus("原目录无法定位，已返回服务器根目录。", true);
            }
        }

        private void OnBeforeExpand(object sender, TreeViewCancelEventArgs e)
        {
            if (!(e.Node.Tag is DirectoryNode data) || data.Readable == false)
            {
                e.Cancel = true;
                return;
            }
            if (data.Listing != null) return;
            e.Cancel = true;
            if (_busy || !IsLive) return;
            var node = e.Node;
            // 延后到原生展开事件完成后，否则同步完成的请求可能再次进入 BeforeExpand。
            BeginInvoke((Action)(async () =>
            {
                if (IsLive && node.TreeView == _tree)
                    await RunBrowseAsync(() => OpenNodeAsync(node, select: false));
            }));
        }

        private async Task OpenNodeAsync(TreeNode node, bool select, bool refresh = false)
        {
            var data = (DirectoryNode)node.Tag;
            if (data.Readable == false) return;
            if (data.Listing == null || refresh)
            {
                var listing = await _client.BrowseAsync(data.Path, _browseCancellation.Token);
                if (!IsLive) return;
                if (listing == null || (data.Path != null && string.IsNullOrWhiteSpace(listing.currentPath)))
                    throw new InvalidOperationException("Agent 未返回有效的目录。");
                ApplyListing(node, listing);
            }
            node.Expand();
            if (select)
            {
                _tree.SelectedNode = node;
                node.EnsureVisible();
            }
            UpdatePath();
            SetStatus(Describe((DirectoryNode)(_tree.SelectedNode ?? _server).Tag));
        }

        private async Task AcceptSelectionAsync()
        {
            var node = _tree.SelectedNode;
            var directory = node?.Tag as DirectoryNode;
            if (directory?.Path == null || directory.Readable == false) return;
            if (directory.Listing == null)
                await OpenNodeAsync(node, select: true);
            if (!IsLive || string.IsNullOrWhiteSpace(directory.Listing?.currentPath)) return;
            _selectedPath = directory.Listing.currentPath;
            DialogResult = DialogResult.OK;
        }

        private async Task GoUpAsync()
        {
            var node = _tree.SelectedNode;
            if (node == null || node == _server) return;
            var data = (DirectoryNode)node.Tag;
            if (data.Listing == null)
            {
                // 未读取的节点来自其树上父级的列表；无需为返回父级发起查询。
                await OpenNodeAsync(node.Parent ?? _server, select: true);
                return;
            }
            var parentPath = data.Listing.parentPath;
            if (string.IsNullOrWhiteSpace(parentPath))
                await OpenNodeAsync(_server, select: true);
            else if (PathMatches(node.Parent, parentPath))
                await OpenNodeAsync(node.Parent, select: true);
            else
                await NavigateToPathAsync(parentPath);
        }

        private async Task NavigateToPathAsync(string path)
        {
            // Agent 同时支持 Windows、Unix、符号链接和挂载入口；只使用它返回的父路径与规范路径。
            var chain = new List<DirectoryBrowse>();
            var visited = new HashSet<string>(StringComparer.Ordinal);
            TreeNode anchor = null;
            while (!string.IsNullOrWhiteSpace(path) && visited.Add(path))
            {
                DirectoryBrowse listing;
                try
                {
                    listing = await _client.BrowseAsync(path, _browseCancellation.Token);
                }
                catch (AgentApiException ex) when (chain.Count > 0 && IsMissingDirectory(ex))
                {
                    // 起始目录可以读取但某一级父目录不可读，仍将已验证的分支作为直接入口。
                    break;
                }
                if (!IsLive) return;
                if (listing == null || string.IsNullOrWhiteSpace(listing.currentPath))
                    throw new InvalidOperationException("Agent 未返回有效的目录。");
                chain.Add(listing);
                anchor = FindChild(_server, listing.currentPath);
                if (anchor != null) break;
                path = listing.parentPath;
            }
            if (!IsLive || chain.Count == 0) return;

            var node = _server;
            for (int i = chain.Count - 1; i >= 0; --i)
            {
                var listing = chain[i];
                var parent = node;
                node = i == chain.Count - 1 && anchor != null ? anchor : FindChild(parent, listing.currentPath);
                if (node == null || ((DirectoryNode)node.Tag).Readable == false)
                {
                    node = CreateNode(listing.currentPath, listing.currentPath);
                    parent.Nodes.Add(node);
                }
                if (((DirectoryNode)node.Tag).Listing == null) ApplyListing(node, listing);
                parent.Expand();
            }
            await OpenNodeAsync(node, select: true);
        }

        private static bool IsMissingDirectory(AgentApiException ex) =>
            ex.StatusCode == HttpStatusCode.BadRequest || ex.StatusCode == HttpStatusCode.NotFound;

        private static TreeNode FindChild(TreeNode parent, string path)
        {
            foreach (TreeNode child in parent.Nodes)
                if (PathMatches(child, path)) return child;
            return null;
        }

        private static bool PathMatches(TreeNode node, string path) => node?.Tag is DirectoryNode data &&
            (string.Equals(data.Path, path, StringComparison.Ordinal) || string.Equals(data.ActualPath, path, StringComparison.Ordinal));

        private void ApplyListing(TreeNode node, DirectoryBrowse listing)
        {
            var data = (DirectoryNode)node.Tag;
            var entries = new Dictionary<string, DirectoryEntry>(StringComparer.Ordinal);
            foreach (var entry in listing.entries ?? Array.Empty<DirectoryEntry>())
                if (entry != null && !string.IsNullOrWhiteSpace(entry.path) && !entries.ContainsKey(entry.path))
                    entries.Add(entry.path, entry);
            var added = new HashSet<string>(StringComparer.Ordinal);
            _tree.BeginUpdate();
            try
            {
                data.Listing = listing;
                node.Nodes.Clear();
                if (node == _server)
                    foreach (var root in listing.roots ?? Array.Empty<string>())
                        if (!string.IsNullOrWhiteSpace(root) && added.Add(root))
                        {
                            entries.TryGetValue(root, out var entry);
                            node.Nodes.Add(CreateNode(root, root, entry));
                        }
                foreach (var entry in listing.entries ?? Array.Empty<DirectoryEntry>())
                    if (entry != null && !string.IsNullOrWhiteSpace(entry.path) && added.Add(entry.path))
                        node.Nodes.Add(CreateNode(entry.path, entry.name, entry));
            }
            finally { _tree.EndUpdate(); }
        }

        private static TreeNode CreateNode(string path, string name, DirectoryEntry entry = null)
        {
            var data = new DirectoryNode(path, entry?.readable, entry?.writable, entry?.hidden == true);
            var text = string.IsNullOrWhiteSpace(name) ? path : name;
            if (data.Hidden) text += " [隐藏]";
            if (data.Readable == false) text += " [不可读]";
            else if (data.Writable == false) text += " [不可写]";
            var node = new TreeNode(text) { Tag = data, ToolTipText = path };
            if (data.Readable != false)
                node.Nodes.Add(new TreeNode("展开以读取"));
            return node;
        }

        private async Task RunBrowseAsync(Func<Task> operation)
        {
            if (_busy || !IsLive) return;
            var restoreTreeFocus = _tree.Focused;
            _busy = true;
            _browseCancellation = new CancellationTokenSource();
            UpdateActions();
            SetStatus("正在读取服务器目录…");
            try { await operation(); }
            catch (AgentApiException ex)
            {
                if (!IsLive) return;
                if (ex.StatusCode == HttpStatusCode.Unauthorized || ex.StatusCode == HttpStatusCode.Forbidden)
                    SetStatus("Agent 拒绝访问，请检查 Token 与浏览权限。", true);
                else if (IsMissingDirectory(ex))
                    SetStatus("目录不存在或 Agent 无权浏览。可以刷新，或选择其他目录。", true);
                else
                    SetStatus("读取失败，Agent 返回 HTTP " + (int)ex.StatusCode + "。请重试。", true);
            }
            catch (TaskCanceledException)
            {
                if (IsLive) SetStatus("读取目录超时或已取消，请刷新重试。", true);
            }
            catch (HttpRequestException)
            {
                if (IsLive) SetStatus("无法连接 Agent，请检查网络和 TLS 设置后重试。", true);
            }
            catch (Exception)
            {
                if (IsLive) SetStatus("无法读取目录，请刷新重试。", true);
            }
            finally
            {
                _browseCancellation.Dispose();
                _browseCancellation = null;
                _busy = false;
                if (IsLive && DialogResult == DialogResult.None)
                {
                    UpdateActions();
                    if (restoreTreeFocus) _tree.Focus();
                }
            }
        }

        private bool IsLive => !_closed && !IsDisposed && !Disposing;

        protected override void OnFormClosed(FormClosedEventArgs e)
        {
            _closed = true;
            _browseCancellation?.Cancel();
            base.OnFormClosed(e);
        }

        private void UpdateActions()
        {
            var folder = (_tree.SelectedNode ?? _server).Tag as DirectoryNode;
            _tree.Enabled = !_busy;
            _up.Enabled = !_busy && folder?.Path != null;
            _refresh.Enabled = !_busy && folder?.Readable != false;
            _accept.Enabled = !_busy && folder?.Path != null && folder.Readable != false;
            UseWaitCursor = _busy;
        }

        private void UpdatePath()
        {
            var folder = (DirectoryNode)(_tree.SelectedNode ?? _server).Tag;
            _path.Text = folder.ActualPath ?? "服务器根目录";
        }

        private void ShowSelection()
        {
            UpdatePath();
            UpdateActions();
            SetStatus(Describe((DirectoryNode)(_tree.SelectedNode ?? _server).Tag));
        }

        private string Describe(DirectoryNode folder)
        {
            if (folder.Readable == false) return "Agent 无权读取此目录，不能选用。";
            var node = _tree.SelectedNode ?? _server;
            if (folder.Path == null)
                return folder.Listing != null && node.Nodes.Count == 0 ? "Agent 未返回可用的目录入口。" : "请选择一个盘符、挂载点或目录。";
            var detail = folder.Listing != null && node.Nodes.Count == 0 ? "此目录没有子目录。" : "可使用所选目录，或展开查看下一级。";
            if (folder.Writable == false) detail += " Agent 对此目录没有写权限。";
            return detail;
        }

        private void SetStatus(string text, bool error = false)
        {
            ZoneDialogLayout.SetStatusStyle(_status, error);
            _status.Text = text;
            _status.AccessibleDescription = text;
        }

        private static Button NewButton(string text) => new ConsoleButton { Text = text, AutoSize = true, Padding = new Padding(8, 2, 8, 2), UseVisualStyleBackColor = true };
    }
}
