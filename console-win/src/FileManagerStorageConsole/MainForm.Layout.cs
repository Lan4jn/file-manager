using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Globalization;
using System.Linq;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Windows.Forms;

namespace FileManagerStorageConsole
{
    public sealed partial class MainForm
    {
        private const string AppTitle = "文件管理器 存储控制台";
        private static readonly string AppVersion = typeof(MainForm).Assembly
            .GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion ?? "—";
        private static readonly TextFormatFlags SingleLine = TextFormatFlags.NoPrefix | TextFormatFlags.VerticalCenter |
            TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis;
        private readonly HostProfileStore _store;
        private ConsoleTheme _theme = ConsoleTheme.Light;
        private Color Ink => _theme.Ink;
        private Color Muted => _theme.Muted;
        private Color Good => _theme.Good;
        private Color Warn => _theme.Warn;
        private Color Error => _theme.Error;
        private Color Accent => _theme.Accent;
        private readonly MenuStrip _menu = new MenuStrip { AccessibleName = "主菜单" };
        private readonly ToolStrip _toolbar = new ToolStrip { AccessibleName = "常用命令", GripStyle = ToolStripGripStyle.Hidden };
        private readonly StatusStrip _status = new StatusStrip { ShowItemToolTips = true, SizingGrip = true };
        private readonly Panel _accentBand = new Panel();
        private readonly TreeView _hosts = new HostTree
        {
            AccessibleName = "主机节点", Dock = DockStyle.Fill, Margin = Padding.Empty, BorderStyle = BorderStyle.None,
            FullRowSelect = true, HideSelection = false, ShowLines = true, ShowRootLines = false, ShowPlusMinus = false,
            ShowNodeToolTips = true, DrawMode = TreeViewDrawMode.OwnerDrawAll, ItemHeight = 26
        };
        private readonly SplitContainer _split = new SplitContainer
        {
            Dock = DockStyle.Fill, Margin = Padding.Empty, FixedPanel = FixedPanel.Panel1, SplitterWidth = 4,
            Size = new Size(1280, 600), Panel1MinSize = 120, Panel2MinSize = 150, SplitterDistance = 248,
            AccessibleName = "调整导航宽度"
        };
        private readonly Label _hostCount = Line();
        private readonly Label _hostAddress = Line();
        private readonly Label _hostToken = Line();
        private readonly Label _hostTls = Line();
        private readonly Label _agentInfo = Line();
        private readonly Label _hostSystem = Line();
        private readonly Label _agentVersion = Line();
        private readonly Label _agentPid = Line();
        private readonly Label _agentMode = Line();
        private readonly List<Control> _propertyDividers = new List<Control>();
        private readonly Label _fingerprintLabel = Line();
        private readonly Label _fingerprintSource = Line();
        private readonly TextBox _fingerprint = new TextBox
        {
            ReadOnly = true, Dock = DockStyle.Fill, AccessibleName = "证书 SHA-256 指纹", Margin = new Padding(3, 4, 5, 0)
        };
        private readonly Button _propertiesToggle = ActionButton("▾");
        private readonly Button _copyFingerprint = ActionButton("复制");
        private readonly Button _copySource = ActionButton("复制行");
        private readonly Button _copyZone = ActionButton("复制行");
        private readonly TableLayoutPanel _right = Table(1, 2);
        private readonly TableLayoutPanel _properties = Table(1, 2);
        private readonly TableLayoutPanel _certificate = Table(4, 1);
        private readonly TabControl _tabs = new ConsoleTabControl { Dock = DockStyle.Fill, Margin = Padding.Empty, AccessibleName = "管理视图", SizeMode = TabSizeMode.Fixed, ItemSize = new Size(129, 25) };
        private readonly TabPage _sourcesTab = new TabPage();
        private readonly TabPage _zonesTab = new TabPage();
        private readonly ToolStripLabel _mode = new ToolStripLabel { Alignment = ToolStripItemAlignment.Right, Overflow = ToolStripItemOverflow.Never };
        private readonly ToolStripLabel _health = new ToolStripLabel { Alignment = ToolStripItemAlignment.Right, Overflow = ToolStripItemOverflow.Never };
        private readonly ToolStripStatusLabel _connection = StatusField("连接地址");
        private readonly ToolStripStatusLabel _statusMode = StatusField("连接模式");
        private readonly ToolStripStatusLabel _replicationStatus = StatusField("复制概览");
        private readonly ToolStripStatusLabel _notice = new ToolStripStatusLabel
        {
            AccessibleName = "操作结果", Spring = true, TextAlign = ContentAlignment.MiddleRight
        };
        private readonly List<ToolStrip> _contextMenus = new List<ToolStrip>();
        private readonly List<Control> _softSurfaces = new List<Control>();
        private readonly Dictionary<Button, List<ToolStripItem>> _commandItems = new Dictionary<Button, List<ToolStripItem>>();
        private readonly Dictionary<Button, Action> _commandActions = new Dictionary<Button, Action>();
        private readonly Dictionary<ToolStripItem, string> _stripIcons = new Dictionary<ToolStripItem, string>();
        private readonly Dictionary<Button, string> _buttonIcons = new Dictionary<Button, string>();
        private readonly ToolTip _hints = new ToolTip();
        private ToolStripItem _copyAddress;
        private ToolStripItem _copyCurrentRow;
        private ToolStripItem _propertiesItem;
        private ToolStripItem _themeItem;
        private ToolStripItem _layoutItem;
        private bool _propertiesOpen = true;
        private bool _httpWarning;
        private bool _layoutDisposed;
        private HostProfile _viewedHost;

        private enum HostView { Sources, Zones, Replication }
        private enum SourceColumn { Number, Name, Type, State, Access, Health, Capacity, Description }
        private enum ZoneColumn { Number, Name, Source, Access, Files, Size, Statistics }

        private static Label Line(string text = "") => new Label
        {
            Text = text, Dock = DockStyle.Fill, TextAlign = ContentAlignment.MiddleLeft, AutoEllipsis = true, Margin = Padding.Empty
        };

        private static ToolStripStatusLabel StatusField(string name) => new ToolStripStatusLabel
        {
            AccessibleName = name, TextAlign = ContentAlignment.MiddleLeft, BorderSides = ToolStripStatusLabelBorderSides.Right,
            Padding = new Padding(6, 0, 7, 0)
        };

        private static TableLayoutPanel Table(int columns, int rows)
        {
            var table = new TableLayoutPanel
            {
                Dock = DockStyle.Fill, ColumnCount = columns, RowCount = rows, Margin = Padding.Empty
            };
            if (rows == 1) table.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            return table;
        }

        private static Button ActionButton(string text) => new ConsoleButton
        {
            Text = text, AutoSize = true, AutoSizeMode = AutoSizeMode.GrowAndShrink,
            Margin = new Padding(0, 0, 3, 0), Padding = new Padding(3, 0, 3, 0),
            MinimumSize = new Size(0, 23), TextImageRelation = TextImageRelation.ImageBeforeText
        };

        private static FlowLayoutPanel Actions(params Control[] items)
        {
            var bar = new FlowLayoutPanel
            {
                Dock = DockStyle.Fill, AutoScroll = true, WrapContents = false, Margin = Padding.Empty, Padding = new Padding(5, 3, 3, 0)
            };
            bar.Controls.AddRange(items);
            return bar;
        }

        private void BuildLayout()
        {
            SuspendLayout();
            var root = Table(1, 5);
            root.RowStyles.Add(new RowStyle(SizeType.Absolute, 2));
            root.RowStyles.Add(new RowStyle(SizeType.Absolute, 24));
            root.RowStyles.Add(new RowStyle(SizeType.Absolute, 32));
            root.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            root.RowStyles.Add(new RowStyle(SizeType.Absolute, 24));
            Controls.Add(root);
            _accentBand.Dock = DockStyle.Fill;
            _accentBand.Margin = Padding.Empty;
            root.Controls.Add(_accentBand, 0, 0);
            foreach (var strip in new ToolStrip[] { _menu, _toolbar, _status })
            {
                strip.Dock = DockStyle.Fill;
                strip.AutoSize = false;
                strip.Margin = Padding.Empty;
            }
            _menu.Padding = new Padding(4, 0, 0, 0);
            _toolbar.Padding = new Padding(4, 1, 4, 1);
            _status.Items.AddRange(new ToolStripItem[] { _connection, _statusMode, _replicationStatus, _notice });
            root.Controls.Add(_menu, 0, 1);
            root.Controls.Add(_toolbar, 0, 2);
            root.Controls.Add(_split, 0, 3);
            root.Controls.Add(_status, 0, 4);
            MainMenuStrip = _menu;
            BuildCommands();
            BuildHostPanel();
            BuildWorkspace();
            ResumeLayout(true);
        }

        private void BuildHostPanel()
        {
            var left = Table(1, 4);
            left.RowStyles.Add(new RowStyle(SizeType.Absolute, 26));
            left.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            left.RowStyles.Add(new RowStyle(SizeType.Absolute, 25));
            left.RowStyles.Add(new RowStyle(SizeType.Absolute, 62));
            var header = Table(2, 1);
            header.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            header.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 137));
            _hostCount.Padding = new Padding(7, 0, 0, 0);
            header.Controls.Add(_hostCount, 0, 0);
            var hostTools = Actions(_addHost, _editHost, _deleteHost);
            hostTools.AutoScroll = false;
            hostTools.Padding = new Padding(1, 1, 0, 0);
            foreach (var button in new[] { _addHost, _editHost, _deleteHost })
            {
                button.AutoSize = false;
                button.Size = new Size(44, 23);
                button.Padding = Padding.Empty;
                button.Margin = new Padding(0, 0, 1, 0);
            }
            header.Controls.Add(hostTools, 1, 0);
            var connectionTitle = Line("连接属性");
            connectionTitle.Padding = new Padding(7, 0, 0, 0);
            var connection = Table(2, 3);
            connection.Padding = new Padding(7, 0, 3, 4);
            connection.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 65));
            connection.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            var names = new[] { "连接地址", "管理令牌", "连接安全" };
            var fields = new[] { _hostAddress, _hostToken, _hostTls };
            for (int i = 0; i < fields.Length; i++)
            {
                connection.RowStyles.Add(new RowStyle(SizeType.Percent, 100F / 3));
                connection.Controls.Add(Line(names[i]), 0, i);
                connection.Controls.Add(fields[i], 1, i);
            }
            _softSurfaces.AddRange(new Control[] { header, connectionTitle, connection });
            left.Controls.Add(header, 0, 0);
            left.Controls.Add(_hosts, 0, 1);
            left.Controls.Add(connectionTitle, 0, 2);
            left.Controls.Add(connection, 0, 3);
            _split.Panel1.Controls.Add(left);
        }

        private void BuildWorkspace()
        {
            _right.RowStyles.Add(new RowStyle(SizeType.Absolute, 58));
            _right.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            _properties.Padding = new Padding(6, 3, 6, 3);
            _properties.RowStyles.Add(new RowStyle(SizeType.Absolute, 24));
            _properties.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            var overview = Table(10, 1);
            overview.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 25));
            _propertiesToggle.AccessibleName = "展开或折叠节点属性";
            _propertiesToggle.Dock = DockStyle.Fill;
            overview.Controls.Add(_propertiesToggle, 0, 0);
            var fields = new[] { _agentInfo, _hostSystem, _agentVersion, _agentPid, _agentMode };
            var widths = new[] { 22F, 24F, 23F, 12F, 19F };
            var names = new[] { "主机", "系统", "Agent 版本", "主服务 PID", "模式" };
            for (int i = 0; i < fields.Length; i++)
            {
                int column = 1 + i * 2;
                overview.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, widths[i]));
                fields[i].AccessibleName = names[i];
                fields[i].Padding = new Padding(5, 0, 4, 0);
                overview.Controls.Add(fields[i], column, 0);
                if (i == fields.Length - 1) continue;
                var divider = new Panel { Dock = DockStyle.Fill, Margin = new Padding(0, 5, 0, 5) };
                overview.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 1));
                overview.Controls.Add(divider, column + 1, 0);
                _propertyDividers.Add(divider);
            }
            _certificate.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 162));
            _certificate.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            _certificate.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 65));
            _certificate.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 86));
            _certificate.Padding = new Padding(4, 0, 0, 0);
            _certificate.MaximumSize = new Size(1006, 0);
            _fingerprintSource.AccessibleName = "指纹来源";
            _fingerprintSource.Padding = new Padding(7, 0, 0, 0);
            _copyFingerprint.AccessibleName = "复制证书指纹";
            _copyFingerprint.Dock = DockStyle.Fill;
            _copyFingerprint.Margin = new Padding(2, 1, 1, 0);
            _certificate.Controls.Add(_fingerprintLabel, 0, 0);
            _certificate.Controls.Add(_fingerprint, 1, 0);
            _certificate.Controls.Add(_copyFingerprint, 2, 0);
            _certificate.Controls.Add(_fingerprintSource, 3, 0);
            _properties.Controls.Add(overview, 0, 0);
            _properties.Controls.Add(_certificate, 0, 1);
            _right.Controls.Add(_properties, 0, 0);
            _right.Controls.Add(_tabs, 0, 1);
            _split.Panel2.Controls.Add(_right);

            AddColumns(_sourceGrid, ("#", 32), ("名称", 154), ("类型", 127), ("状态", 104), ("访问模式", 85),
                ("健康", 84), ("容量占用", 200), ("描述", 160));
            AddColumns(_zoneGrid, ("#", 32), ("文件区名称", 145), ("所属数据源 / 类型", 230), ("访问模式", 85),
                ("文件数", 85), ("总容量", 110), ("最后统计", 162));
            _zoneFilter.Width = 146;
            _zoneFilter.Margin = new Padding(0, 1, 7, 0);
            BuildInventoryTab(_sourcesTab, _sourceGrid, _sourceStatus, _copySource,
                Actions(_addSource, _editSource, _testSource, _toggleSource, _defaultSource, _scanSource, _deleteSource));
            BuildInventoryTab(_zonesTab, _zoneGrid, _zoneStatus, _copyZone,
                Actions(new Label { Text = "数据源筛选", AutoSize = true, Margin = new Padding(1, 4, 4, 0) },
                    _zoneFilter, _addZone, _scanZone, _replication, _deleteZone));
            _tabs.TabPages.AddRange(new[] { _sourcesTab, _zonesTab });
            _softSurfaces.Add(_properties);
        }

        private void BuildInventoryTab(TabPage tab, DataGridView grid, Label status, Button copy, FlowLayoutPanel actions)
        {
            var body = Table(1, 3);
            body.RowStyles.Add(new RowStyle(SizeType.Absolute, 30));
            body.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            body.RowStyles.Add(new RowStyle(SizeType.Absolute, 27));
            var detail = Table(2, 1);
            detail.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            detail.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 90));
            status.Padding = new Padding(7, 0, 3, 0);
            copy.Dock = DockStyle.Fill;
            copy.Margin = new Padding(2, 1, 4, 1);
            detail.Controls.Add(status, 0, 0);
            detail.Controls.Add(copy, 1, 0);
            body.Controls.Add(actions, 0, 0);
            body.Controls.Add(grid, 0, 1);
            body.Controls.Add(detail, 0, 2);
            tab.Controls.Add(body);
            _softSurfaces.AddRange(new Control[] { actions, detail });
        }

        private void BuildCommands()
        {
            AddMenu("文件(&F)", Command(_refresh, "refresh", shortcut: Keys.F5),
                _copyCurrentRow = Command("复制行", CopyCurrentRow, "copy"), new ToolStripSeparator(),
                Command("退出", Close, "remove"));
            ((ToolStripMenuItem)_copyCurrentRow).ShortcutKeyDisplayString = "Ctrl+C";
            AddMenu("主机(&H)", Command(_connect, "connect"), Command(_disconnect, "disconnect", trackText: true), new ToolStripSeparator(),
                Command(_addHost, "add", "新增主机"), Command(_editHost, "edit", "编辑主机"),
                Command(_deleteHost, "remove", "移除主机"), _copyAddress = Command("复制地址", CopyAddress, "copy"),
                new ToolStripSeparator(), Command(_remoteInstall, "source"));
            AddMenu("数据源(&D)", Command("数据源管理", () => ShowView(HostView.Sources), "source"), new ToolStripSeparator(),
                Command(_addSource, "add"), Command(_editSource, "edit", "编辑数据源"), Command(_testSource, "check"),
                Command(_toggleSource, "check", trackText: true), Command(_defaultSource, "check"), Command(_scanSource, "scan"),
                Command(_deleteSource, "remove"));
            AddMenu("文件区(&Z)", Command("文件区管理", () => ShowView(HostView.Zones), "zone"), new ToolStripSeparator(),
                Command(_addZone, "add"), Command(_scanZone, "scan"), Command(_deleteZone, "remove"));
            AddMenu("容灾(&R)", Command(_replication, "shield", "副本与容灾"));
            AddMenu("视图(&V)", _propertiesItem = Command("节点属性", ToggleProperties, "view"),
                _layoutItem = Command("切换布局", ToggleLayout, "view"), _themeItem = Command("深色主题", ToggleTheme, "theme"));
            ((ToolStripDropDownMenu)_themeItem.Owner).ShowCheckMargin = true;
            AddMenu("帮助(&H)", Command("操作指南", () => MessageBox.Show(this,
                "选择主机后点击连接；不会自动连接。点击列头排序，右键查看操作。\nF5 刷新；Ctrl+C 复制当前选中行。",
                "操作指南", MessageBoxButtons.OK, MessageBoxIcon.Information), "help"),
                Command("关于存储控制台", () => MessageBox.Show(this, AppTitle + "\n" + AppVersion,
                    "关于存储控制台", MessageBoxButtons.OK, MessageBoxIcon.Information), "help"));
            _toolbar.Items.AddRange(new[] { ToolCommand(_connect, "connect"), ToolCommand(_disconnect, "disconnect", true),
                ToolCommand(_refresh, "refresh"), ToolCommand(_remoteInstall, "source"), new ToolStripSeparator(), ToolCommand(_addSource, "add"),
                ToolCommand(_addZone, "zone"), ToolCommand(_scanZone, "scan"), ToolCommand(_replication, "shield", label: "副本与容灾") });
            var themeButton = new ToolStripButton("主题") { Alignment = ToolStripItemAlignment.Right, Overflow = ToolStripItemOverflow.Never };
            themeButton.Click += (sender, args) => ToggleTheme();
            _stripIcons.Add(themeButton, "theme");
            _toolbar.Items.AddRange(new ToolStripItem[] { themeButton, _health, _mode });
            _hosts.ContextMenuStrip = Context(Command(_connect, "connect"), Command(_disconnect, "disconnect", trackText: true),
                Command(_editHost, "edit", "编辑主机"), Command("复制地址", CopyAddress, "copy"), Command(_deleteHost, "remove", "移除主机"));
            _hosts.ContextMenuStrip.Opening += (sender, args) =>
            {
                args.Cancel = SelectedProfile == null;
                _hosts.ContextMenuStrip.Items[1].Enabled = _disconnect.Enabled && SessionMatchesSelection(_session);
                _hosts.ContextMenuStrip.Items[3].Enabled = _copyAddress.Enabled;
            };
            _sourceGrid.ContextMenuStrip = Context(Command(_editSource, "edit", "编辑数据源"), Command(_testSource, "check"),
                Command(_toggleSource, "check", trackText: true), Command(_defaultSource, "check"), Command(_copySource, "copy"),
                Command(_deleteSource, "remove"));
            _zoneGrid.ContextMenuStrip = Context(Command(_replication, "shield", "副本与容灾"), Command(_copyZone, "copy"), Command(_deleteZone, "remove"));
            foreach (var pair in new[] { (_addSource, "add"), (_editSource, "edit"), (_testSource, "check"),
                (_toggleSource, "check"), (_defaultSource, "check"), (_scanSource, "scan"), (_deleteSource, "remove"),
                (_addZone, "zone"), (_scanZone, "scan"), (_replication, "shield"), (_deleteZone, "remove"),
                (_copySource, "copy"), (_copyZone, "copy") })
                _buttonIcons.Add(pair.Item1, pair.Item2);
        }

        private void AddMenu(string label, params ToolStripItem[] items)
        {
            var group = new ToolStripMenuItem(label);
            group.DropDownItems.AddRange(items);
            _menu.Items.Add(group);
        }

        private ContextMenuStrip Context(params ToolStripItem[] items)
        {
            var menu = new ContextMenuStrip();
            menu.Items.AddRange(items);
            _contextMenus.Add(menu);
            return menu;
        }

        private ToolStripMenuItem Command(string label, Action action, string glyph, Keys shortcut = Keys.None)
        {
            var item = new ToolStripMenuItem(label) { ShortcutKeys = shortcut };
            _stripIcons.Add(item, glyph);
            item.Click += (sender, args) => action();
            return item;
        }

        private ToolStripMenuItem Command(Button action, string glyph, string label = null, Keys shortcut = Keys.None, bool trackText = false)
        {
            var item = Command(label ?? action.Text, () => InvokeAction(action), glyph, shortcut);
            RegisterCommand(action, item, trackText);
            return item;
        }

        private ToolStripItem ToolCommand(Button action, string glyph, bool trackText = false, string label = null)
        {
            var item = new ToolStripButton(label ?? action.Text) { DisplayStyle = ToolStripItemDisplayStyle.ImageAndText };
            item.Click += (sender, args) => InvokeAction(action);
            _stripIcons.Add(item, glyph);
            RegisterCommand(action, item, trackText);
            return item;
        }

        private void BindAction(Button button, Action action)
        {
            _commandActions.Add(button, action);
            button.Click += (sender, args) => action();
        }

        private void InvokeAction(Button button)
        {
            if (!button.Enabled) return;
            if (_commandActions.TryGetValue(button, out var action)) action();
            else button.PerformClick();
        }

        private void RegisterCommand(Button button, ToolStripItem item, bool trackText)
        {
            if (!_commandItems.TryGetValue(button, out var items)) _commandItems.Add(button, items = new List<ToolStripItem>());
            items.Add(item);
            if (trackText) button.TextChanged += (sender, args) => item.Text = button.Text;
        }

        private void WireNavigation()
        {
            _hosts.DrawNode += DrawHostNode;
            _hosts.AfterSelect += (sender, args) =>
            {
                if (_rendering || _closing) return;
                var profile = SelectedProfile;
                if (!ReferenceEquals(_viewedHost, profile))
                {
                    _viewedHost = profile;
                    _zoneFilter.SelectedIndex = _zoneFilter.Items.Count > 0 ? 0 : -1;
                    RenderInventory();
                }
                if (args.Node?.Tag is HostView view && args.Action != TreeViewAction.ByMouse) ShowView(view);
                UpdateHostPresentation();
                UpdateAvailability();
            };
            _hosts.NodeMouseClick += (sender, args) =>
            {
                if (args.Button != MouseButtons.Left) return;
                if (args.Node.Tag is HostView view) ActivateHostView(view);
                else if (args.X < 19) args.Node.Toggle();
                else args.Node.Expand();
            };
            _hosts.KeyDown += (sender, args) =>
            {
                if (args.KeyCode == Keys.Enter && _hosts.SelectedNode?.Tag is HostView view)
                {
                    ActivateHostView(view);
                    args.SuppressKeyPress = true;
                }
            };
            foreach (var grid in new[] { _sourceGrid, _zoneGrid })
            {
                grid.KeyDown += (sender, args) =>
                {
                    if (args.KeyData != (Keys.Control | Keys.C) || grid.CurrentRow == null) return;
                    CopyRow(grid);
                    args.SuppressKeyPress = true;
                };
                grid.ContextMenuStrip.Opening += (sender, args) => args.Cancel = grid.CurrentRow == null;
                grid.CellFormatting += (sender, args) =>
                {
                    if (args.RowIndex >= 0 && args.ColumnIndex == 0)
                    {
                        args.Value = (args.RowIndex + 1).ToString(CultureInfo.InvariantCulture);
                        args.FormattingApplied = true;
                    }
                };
                grid.SortCompare += CompareGridRows;
            }
            _tabs.SelectedIndexChanged += (sender, args) =>
            {
                _hosts.Invalidate();
                UpdateAvailability();
            };
            _propertiesToggle.Click += (sender, args) => ToggleProperties();
            _copyFingerprint.Click += (sender, args) => CopyText(_fingerprint.Text, "已复制证书指纹。");
            _copySource.Click += (sender, args) => CopyRow(_sourceGrid);
            _copyZone.Click += (sender, args) => CopyRow(_zoneGrid);
            Resize += (sender, args) => _layoutItem.Text = WindowState == FormWindowState.Maximized ? "还原窗口" : "最大化窗口";
        }

        private void BindHostTree(HostProfile selectedProfile)
        {
            HostProfile priorSelection = SelectedProfile;
            var expanded = new HashSet<HostProfile>(_hosts.Nodes.Cast<TreeNode>().Where(node => node.IsExpanded)
                .Select(node => (HostProfile)node.Tag));
            bool wasRendering = _rendering;
            _rendering = true;
            _hosts.BeginUpdate();
            try
            {
                _hosts.Nodes.Clear();
                foreach (var profile in _profiles)
                {
                    var node = new TreeNode(Present(profile.Name)) { Tag = profile, ToolTipText = Present(profile.BaseUrl) };
                    foreach (HostView view in Enum.GetValues(typeof(HostView))) node.Nodes.Add(new TreeNode { Tag = view });
                    _hosts.Nodes.Add(node);
                    if (expanded.Contains(profile)) node.Expand();
                }
                _hosts.SelectedNode = _hosts.Nodes.Cast<TreeNode>().FirstOrDefault(node => ReferenceEquals(node.Tag, selectedProfile)) ??
                    _hosts.Nodes.Cast<TreeNode>().FirstOrDefault();
                _hosts.SelectedNode?.Expand();
            }
            finally { _hosts.EndUpdate(); _rendering = wasRendering; }
            _viewedHost = SelectedProfile;
            if (!ReferenceEquals(priorSelection, _viewedHost) && _zoneFilter.Items.Count > 0) _zoneFilter.SelectedIndex = 0;
            RenderInventory();
        }

        // Id is persisted metadata and can be duplicated or missing in manually repaired archives.
        private static bool IsSessionProfile(Session session, HostProfile profile) =>
            profile != null && ReferenceEquals(session?.Profile, profile);

        private bool SessionMatchesSelection(Session session)
        {
            var profile = SelectedProfile;
            return session != null && (IsSessionProfile(session, profile) || (_store == null && profile == null));
        }

        private void ShowView(HostView view) => _tabs.SelectedTab = view == HostView.Sources ? _sourcesTab : _zonesTab;

        private void ActivateHostView(HostView view)
        {
            ShowView(view);
            if (view == HostView.Replication && _replication.Enabled) _replication.PerformClick();
        }

        private void ToggleProperties()
        {
            _propertiesOpen = !_propertiesOpen;
            _propertiesToggle.Text = _propertiesOpen ? "▾" : "▸";
            _right.RowStyles[0].Height = (float)Math.Round((_propertiesOpen ? 58 : 32) * CurrentAutoScaleDimensions.Height / 96F);
            _certificate.Visible = _propertiesOpen;
            ((ToolStripMenuItem)_propertiesItem).Checked = _propertiesOpen;
        }

        private void ToggleLayout() => WindowState = WindowState == FormWindowState.Maximized ? FormWindowState.Normal : FormWindowState.Maximized;

        private void ToggleTheme()
        {
            ApplyTheme(_theme.IsDark ? ConsoleTheme.Light : ConsoleTheme.Dark);
            if (_store == null) return;
            try { _theme.Save(); }
            catch (Exception ex) { SetNotice("无法保存主题偏好：" + TextOf(ex), Warn); }
        }

        private void UpdateHostPresentation()
        {
            Session session = SessionMatchesSelection(_session) ? _session : null;
            HostProfile profile = SelectedProfile ?? session?.Profile;
            AgentInfo info = session?.Info;
            bool online = session?.Authenticated == true;
            bool connecting = session != null && !online;
            _hostCount.Text = $"主机节点 ({_profiles.Count:00})";
            string connectivity = profile == null ? "无节点" : $"{Present(profile.Name)} [{(online ? "已连接" : connecting ? "连接中" : "未连接")}]";
            Text = $"{AppTitle} ({AppVersion}) — {connectivity}";
            _hostAddress.Text = Present(profile?.BaseUrl);
            _hostToken.Text = profile == null ? "—" : string.IsNullOrEmpty(profile.EncryptedToken) ? "未配置" : "DPAPI 已保护";
            string lastConnected = profile?.LastConnectedAt?.ToLocalTime().ToString("yyyy-MM-dd HH:mm", CultureInfo.InvariantCulture) ?? "从未连接";
            _hints.SetToolTip(_hostAddress, profile == null ? null : $"{profile.BaseUrl} · 上次连接：{lastConnected}");
            _connection.Text = "● " + (profile?.BaseUrl ?? "无节点");
            _connection.ToolTipText = connectivity + " · " + _connection.Text;
            _connection.ForeColor = online ? Good : connecting ? Accent : Muted;
            string mode = session?.InfoError != null ? "运行模式未知" : !online ? "离线" :
                session.ControlOffline ? "主服务未运行" : info == null ? "已连接" : "在线热同步";
            _mode.Text = "● " + mode;
            _statusMode.Text = mode;
            _mode.ForeColor = _statusMode.ForeColor = session?.InfoError != null ? Error : !online ? Muted :
                session.ControlOffline ? Warn : Good;
            _agentInfo.Text = profile == null ? "尚无主机节点，请先新增" : session?.InfoError != null ?
                "无法刷新：" + session.InfoError : "主机  " + Present(info?.hostName ?? profile.Name);
            _hostSystem.Text = "系统  " + Present(info?.osName) + (string.IsNullOrEmpty(info?.osArch) ? "" : " / " + info.osArch);
            _agentVersion.Text = "Agent  " + Present(info?.version);
            _agentPid.Text = "PID  " + (session?.ControlOffline == true ? "—" : info?.mainServerPid?.ToString(CultureInfo.InvariantCulture) ?? "—");
            _agentMode.Text = "模式  " + mode;
            foreach (var field in new[] { _agentInfo, _hostSystem, _agentVersion, _agentPid, _agentMode })
            {
                field.AccessibleDescription = field.Text;
                _hints.SetToolTip(field, field.Text);
            }
            string activeHost = _session == null ? null : Present(_session.Profile.Name);
            string disconnectHint = activeHost == null ? "当前没有连接" :
                $"{(_session.Authenticated ? "断开与" : "取消与")}「{activeHost}」的连接";
            if (activeHost != null && session == null)
            {
                _statusMode.Text = $"{(_session.Authenticated ? "仍连接" : "正在连接")}「{activeHost}」";
                _statusMode.ForeColor = _session.Authenticated ? Good : Accent;
                disconnectHint = $"正在浏览「{profile?.Name}」，{_statusMode.Text}（{_session.Profile.BaseUrl}）。" + disconnectHint;
            }
            _statusMode.ToolTipText = _statusMode.AccessibleDescription = session?.InfoError != null ?
                "无法刷新 Agent 身份和状态：" + session.InfoError : session?.ControlOffline == true ?
                    AgentApiClient.OfflineControlMessage : disconnectHint;
            foreach (var item in _commandItems[_disconnect]) item.ToolTipText = item.AccessibleDescription = disconnectHint;
            RenderCertificate(session, info);
            UpdateOperationalStatus();
            _hosts.Invalidate();
        }

        private void UpdateOperationalStatus()
        {
            bool showsOperation = _session == null || SessionMatchesSelection(_session);
            _health.Text = showsOperation ? _healthText : "存储健康 —";
            _health.ForeColor = showsOperation ? _healthTone : Muted;
            _replicationStatus.Text = showsOperation ? _replicationText : "备副本 — · 待处理 — · 死信 —";
            _replicationStatus.ForeColor = showsOperation ? _replicationTone : Muted;
            _replicationStatus.ToolTipText = _replicationStatus.AccessibleDescription =
                showsOperation ? _replicationHint : _replicationStatus.Text;
        }

        private void UpdateCommandSurfaces()
        {
            _copySource.Enabled = SelectedSource != null;
            _copyZone.Enabled = SelectedZone != null;
            _copyCurrentRow.Enabled = _tabs.SelectedTab == _zonesTab ? _copyZone.Enabled : _copySource.Enabled;
            _copyAddress.Enabled = !string.IsNullOrWhiteSpace(SelectedProfile?.BaseUrl);
            string hex = _fingerprint.Text.Replace(":", "").Replace("-", "");
            _copyFingerprint.Enabled = !_httpWarning && hex.Length == 64 && hex.All(Uri.IsHexDigit);
            foreach (var pair in _commandItems)
                foreach (var item in pair.Value) item.Enabled = pair.Key.Enabled;
            var source = SelectedSource;
            var zone = SelectedZone;
            _sourceStatus.Text = _sourceSummary + (source == null ? "" : $"   ·   {Present(source.name)}   ·   {SourceType(source.type)}");
            _zoneStatus.Text = _zoneSummary + (zone == null ? "" : $"   ·   {FirstText(zone.displayName, zone.physicalName)}   ·   {Present(zone.physicalName)}");
            _hints.SetToolTip(_sourceStatus, _sourceStatus.Text);
            _hints.SetToolTip(_zoneStatus, _zoneStatus.Text);
        }

        private void UpdateInventoryCounts()
        {
            var active = SessionMatchesSelection(_session) && _session.Authenticated ? _session : null;
            _sourcesTab.Text = $"数据源管理 ({active?.Sources.Length ?? 0})";
            _zonesTab.Text = $"文件区管理 ({active?.Zones.Length ?? 0})";
            foreach (TreeNode node in _hosts.Nodes)
            {
                HostProfile profile = (HostProfile)node.Tag;
                bool online = _session?.Authenticated == true && IsSessionProfile(_session, profile);
                node.Nodes[0].Text = $"数据源管理 ({(online ? _session.Sources.Length.ToString(CultureInfo.InvariantCulture) : "—")})";
                node.Nodes[1].Text = $"文件区管理 ({(online ? _session.Zones.Length.ToString(CultureInfo.InvariantCulture) : "—")})";
                node.Nodes[2].Text = "复制与容灾";
            }
            UpdateHostPresentation();
        }

        private void DrawHostNode(object sender, DrawTreeNodeEventArgs args)
        {
            if (args.Bounds.Height <= 0) return;
            TreeNode node = args.Node;
            bool root = node.Tag is HostProfile;
            bool selected = node == _hosts.SelectedNode || (root ? node : node.Parent) ==
                (_hosts.SelectedNode?.Parent ?? _hosts.SelectedNode) && (root ||
                    (HostView)node.Tag == (_tabs.SelectedTab == _sourcesTab ? HostView.Sources : HostView.Zones));
            var bounds = new Rectangle(0, args.Bounds.Top, _hosts.ClientSize.Width, args.Bounds.Height);
            using (var fill = new SolidBrush(selected ? _theme.Selection : _theme.Paper)) args.Graphics.FillRectangle(fill, bounds);
            if (selected)
                using (var accent = new SolidBrush(Accent)) args.Graphics.FillRectangle(accent, 0, bounds.Top, 2, bounds.Height);
            int x = root ? 19 : 34;
            int y = bounds.Top + (bounds.Height - 14) / 2;
            if (!root)
                using (var treeLine = new Pen(_theme.SubtleLine) { DashStyle = DashStyle.Dot })
                {
                    int middle = bounds.Top + bounds.Height / 2;
                    args.Graphics.DrawLine(treeLine, 11, bounds.Top, 11, node.NextNode != null ? bounds.Bottom : middle);
                    args.Graphics.DrawLine(treeLine, 11, middle, 31, middle);
                }
            if (root) TextRenderer.DrawText(args.Graphics, node.IsExpanded ? "▾" : "▸", Font, new Rectangle(2, bounds.Top, 17, bounds.Height), Muted, SingleLine | TextFormatFlags.HorizontalCenter);
            string glyph = root ? "host" : (HostView)node.Tag == HostView.Sources ? "source" : (HostView)node.Tag == HostView.Zones ? "zone" : "shield";
            DrawGlyph(args.Graphics, glyph, x, y);
            bool online = root && _session?.Authenticated == true && IsSessionProfile(_session, (HostProfile)node.Tag);
            int statusWidth = root ? 53 : 2;
            TextRenderer.DrawText(args.Graphics, node.Text, Font, new Rectangle(x + 17, bounds.Top,
                Math.Max(1, bounds.Width - x - 17 - statusWidth), bounds.Height), Ink, SingleLine);
            if (root && bounds.Width > 83)
            {
                using (var dot = new SolidBrush(online ? Good : _theme.Hint)) args.Graphics.FillEllipse(dot, bounds.Width - 49, y + 4, 7, 7);
                TextRenderer.DrawText(args.Graphics, online ? "在线" : "离线", Font,
                    new Rectangle(bounds.Width - 39, bounds.Top, 39, bounds.Height), online ? Good : Muted, SingleLine);
            }
            if (node == _hosts.SelectedNode && _hosts.Focused) ControlPaint.DrawFocusRectangle(args.Graphics, Rectangle.Inflate(bounds, -3, -1), Ink, _theme.Selection);
        }

        private const int WmContextMenu = 0x007B;

        // Native keyboard context menus use lParam = -1 and keep the current selection.
        private static bool TryMouseContextPoint(Control control, Message message, out Point point)
        {
            point = Point.Empty;
            if (message.Msg != WmContextMenu || message.LParam == new IntPtr(-1)) return false;
            int screen = unchecked((int)message.LParam.ToInt64());
            point = control.PointToClient(new Point(unchecked((short)screen), unchecked((short)(screen >> 16))));
            return true;
        }

        private sealed class HostTree : TreeView
        {
            protected override void WndProc(ref Message message)
            {
                if (TryMouseContextPoint(this, message, out Point point))
                {
                    var node = GetNodeAt(point) ?? GetNodeAt(Math.Min(ClientSize.Width - 1, 40), point.Y);
                    if (node == null) return;
                    SelectedNode = node;
                }
                base.WndProc(ref message);
            }
        }

        private sealed class InventoryGrid : DataGridView
        {
            protected override void WndProc(ref Message message)
            {
                if (TryMouseContextPoint(this, message, out Point point))
                {
                    HitTestInfo hit = HitTest(point.X, point.Y);
                    if (hit.RowIndex < 0 || hit.Type != DataGridViewHitTestType.Cell && hit.Type != DataGridViewHitTestType.RowHeader) return;
                    CurrentCell = Rows[hit.RowIndex].Cells[Math.Max(0, hit.ColumnIndex)];
                }
                base.WndProc(ref message);
            }
        }

        private static DataGridView CreateGrid(string name) => new InventoryGrid
        {
            AccessibleName = name, Dock = DockStyle.Fill, Margin = Padding.Empty, ReadOnly = true, MultiSelect = false,
            SelectionMode = DataGridViewSelectionMode.FullRowSelect, ClipboardCopyMode = DataGridViewClipboardCopyMode.Disable,
            AllowUserToAddRows = false, AllowUserToDeleteRows = false, AllowUserToResizeRows = false,
            RowHeadersVisible = false, EnableHeadersVisualStyles = false
        };

        private static void AddColumns(DataGridView grid, params (string title, int width)[] columns)
        {
            for (int i = 0; i < columns.Length; i++)
            {
                var c = columns[i];
                grid.Columns.Add(new DataGridViewTextBoxColumn
                {
                    Name = "Column" + i, HeaderText = c.title, Width = c.width, MinimumWidth = i == 0 ? 32 : Math.Min(c.width, 68),
                    SortMode = i == 0 ? DataGridViewColumnSortMode.NotSortable : DataGridViewColumnSortMode.Automatic
                });
            }
            grid.Columns[0].DefaultCellStyle.Alignment = DataGridViewContentAlignment.MiddleCenter;
            grid.Columns[columns.Length - 1].AutoSizeMode = DataGridViewAutoSizeColumnMode.Fill;
        }

        private void CopyCurrentRow() => CopyRow(_tabs.SelectedTab == _zonesTab ? _zoneGrid : _sourceGrid);
        private void CopyAddress() => CopyText(SelectedProfile?.BaseUrl, "已复制连接地址。");

        private void CopyRow(DataGridView grid)
        {
            if (grid.CurrentRow != null)
                CopyText(string.Join("\t", grid.CurrentRow.Cells.Cast<DataGridViewCell>().Skip(1).Select(cell =>
                    Convert.ToString(cell.Value, CultureInfo.CurrentCulture))), "已复制选中行。");
        }

        private void CopyText(string text, string success)
        {
            if (string.IsNullOrWhiteSpace(text)) return;
            try { Clipboard.SetText(text); SetNotice(success, Good); }
            catch (ExternalException) { SetNotice("剪贴板不可用，未复制。", Warn); }
        }

        internal void ApplyTheme(ConsoleTheme theme)
        {
            ConsoleTheme previous = _theme;
            Color[] old = { previous.Ink, previous.Muted, previous.Good, previous.Warn, previous.Error, previous.Accent };
            var stateItems = new ToolStripItem[] { _connection, _mode, _health, _statusMode, _replicationStatus, _notice };
            Color[] itemColors = stateItems.Select(item => item.ForeColor).ToArray();
            Color[] labelColors = { _sourceStatus.ForeColor, _zoneStatus.ForeColor };
            _theme = theme ?? ConsoleTheme.Light;
            theme = _theme;
            theme.Apply(this);
            _menu.BackColor = theme.Soft;
            _toolbar.BackColor = _status.BackColor = theme.Face;
            _split.BackColor = theme.Line;
            _split.Panel1.BackColor = _split.Panel2.BackColor = _hosts.BackColor = theme.Paper;
            _accentBand.BackColor = theme.Stripe;
            foreach (var surface in _softSurfaces) surface.BackColor = theme.Soft;
            foreach (var divider in _propertyDividers) divider.BackColor = theme.SubtleLine;
            _agentVersion.Font = _agentPid.Font = _hostAddress.Font = _connection.Font = _fingerprint.Font = ConsoleTheme.MonoFont;
            _hostAddress.ForeColor = _hostToken.ForeColor = Muted;
            for (int i = 0; i < stateItems.Length; i++) stateItems[i].ForeColor = MapTone(itemColors[i]);
            _sourceStatus.ForeColor = MapTone(labelColors[0]);
            _zoneStatus.ForeColor = MapTone(labelColors[1]);
            _healthTone = MapTone(_healthTone);
            _replicationTone = MapTone(_replicationTone);
            UpdateOperationalStatus();
            foreach (var pair in _stripIcons)
            {
                Image oldImage = pair.Key.Image;
                pair.Key.Image = GlyphImage(pair.Value);
                oldImage?.Dispose();
            }
            foreach (var pair in _buttonIcons)
            {
                Image oldImage = pair.Key.Image;
                pair.Key.Image = GlyphImage(pair.Value);
                oldImage?.Dispose();
                theme.StyleButton(pair.Key, pair.Value == "remove" ? ConsoleButtonRole.Danger : ConsoleButtonRole.Plain);
                if (pair.Key.Parent is FlowLayoutPanel && pair.Key.AutoSize)
                {
                    int width = pair.Key.PreferredSize.Width;
                    pair.Key.AutoSize = false;
                    pair.Key.Size = new Size(width, (int)Math.Round(24 * CurrentAutoScaleDimensions.Height / 96F));
                }
            }
            theme.StyleButton(_deleteHost, ConsoleButtonRole.Danger);
            theme.StyleButton(_propertiesToggle, ConsoleButtonRole.Plain);
            ((ToolStripMenuItem)_themeItem).Checked = theme.IsDark;
            ((ToolStripMenuItem)_propertiesItem).Checked = _propertiesOpen;
            UpdateCertificateColors();
            RestyleInventoryRows();
            _hosts.Invalidate();

            Color MapTone(Color color)
            {
                if (color == old[0]) return Ink;
                if (color == old[2]) return Good;
                if (color == old[3]) return Warn;
                if (color == old[4]) return Error;
                if (color == old[5]) return Accent;
                return Muted;
            }
        }

        private void UpdateCertificateColors()
        {
            _theme.StyleField(_fingerprint);
            _fingerprint.Font = ConsoleTheme.MonoFont;
            _certificate.BackColor = _httpWarning ? _theme.HttpBackground : _theme.Soft;
            _fingerprint.BackColor = _httpWarning ? _theme.HttpBackground : _theme.Paper;
            _hostTls.ForeColor = _fingerprint.ForeColor = _fingerprintLabel.ForeColor = _httpWarning ? Warn : Muted;
            _fingerprintSource.ForeColor = Muted;
        }

        private Bitmap GlyphImage(string glyph)
        {
            var image = new Bitmap(16, 16);
            using (var graphics = Graphics.FromImage(image)) DrawGlyph(graphics, glyph, 0, 0);
            return image;
        }

        private void DrawGlyph(Graphics g, string glyph, int x, int y)
        {
            var color = glyph == "remove" ? Error : glyph == "zone" || glyph == "disconnect" ? Warn :
                glyph == "add" || glyph == "check" ? Good : glyph == "source" || glyph == "shield" ? _theme.Teal : Accent;
            using (var pen = new Pen(color, 1.25F))
            {
                GraphicsState state = g.Save();
                g.SmoothingMode = SmoothingMode.AntiAlias;
                g.TranslateTransform(x, y);
                switch (glyph)
                {
                    case "host": g.DrawRectangle(pen, 2, 2, 12, 5); g.DrawRectangle(pen, 2, 9, 12, 5); g.DrawLine(pen, 4, 4, 6, 4); g.DrawLine(pen, 4, 11, 6, 11); break;
                    case "source": g.DrawEllipse(pen, 2, 2, 12, 5); g.DrawLine(pen, 2, 4, 2, 12); g.DrawLine(pen, 14, 4, 14, 12); g.DrawArc(pen, 2, 9, 12, 5, 0, 180); g.DrawArc(pen, 2, 5, 12, 5, 0, 180); break;
                    case "zone": Path(1, 4, 6, 4, 8, 6, 14, 6, 14, 13, 1, 13, 1, 4); break;
                    case "shield": Path(8, 1, 14, 3, 14, 8, 12, 12, 8, 15, 4, 12, 2, 8, 2, 3, 8, 1); Path(5, 8, 7, 10, 11, 6); break;
                    case "connect": case "disconnect": Path(5, 1, 5, 5); Path(11, 1, 11, 5); Path(3, 5, 13, 5, 13, 8, 10, 11, 8, 11, 8, 15); Path(3, 5, 3, 8, 6, 11, 8, 11); if (glyph == "disconnect") Path(1, 1, 15, 15); break;
                    case "add": Path(2, 8, 14, 8); Path(8, 2, 8, 14); break;
                    case "edit": Path(3, 10, 11, 2, 14, 5, 6, 13, 2, 14, 3, 10); break;
                    case "remove": Path(2, 4, 14, 4); Path(5, 4, 5, 2, 11, 2, 11, 4); Path(4, 4, 5, 14, 11, 14, 12, 4); break;
                    case "refresh": g.DrawArc(pen, 2, 2, 12, 12, 35, 300); Path(14, 2, 14, 7, 9, 7); break;
                    case "scan": Path(1, 6, 1, 2, 5, 2); Path(11, 2, 15, 2, 15, 6); Path(15, 10, 15, 14, 11, 14); Path(5, 14, 1, 14, 1, 10); Path(2, 8, 14, 8); break;
                    case "check": Path(2, 8, 6, 12, 14, 3); break;
                    case "copy": g.DrawRectangle(pen, 6, 5, 8, 9); Path(3, 11, 2, 11, 2, 2, 10, 2, 10, 3); break;
                    case "theme": g.DrawArc(pen, 2, 2, 12, 12, 15, 235); g.DrawArc(pen, 6, 0, 10, 10, 40, 165); break;
                    case "help": g.DrawArc(pen, 4, 2, 8, 6, 180, 230); Path(8, 8, 8, 10); Path(8, 13, 8, 14); break;
                    default: g.DrawRectangle(pen, 1, 3, 14, 10); Path(1, 6, 15, 6); Path(5, 6, 5, 13); break;
                }
                g.Restore(state);
                void Path(params int[] coordinates) => g.DrawLines(pen, Enumerable.Range(0, coordinates.Length / 2)
                    .Select(i => new Point(coordinates[2 * i], coordinates[2 * i + 1])).ToArray());
            }
        }

        private void DisposeLayoutResources()
        {
            if (_layoutDisposed) return;
            _layoutDisposed = true;
            foreach (var image in _stripIcons.Keys.Select(item => item.Image).Concat(_buttonIcons.Keys.Select(button => button.Image))) image?.Dispose();
            foreach (var context in _contextMenus) context.Dispose();
            _hints.Dispose();
            _connect.Dispose();
            _disconnect.Dispose();
            _refresh.Dispose();
            Icon?.Dispose();
        }
    }
}
