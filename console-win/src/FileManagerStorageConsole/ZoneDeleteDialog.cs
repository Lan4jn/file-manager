using System;
using System.Drawing;
using System.Windows.Forms;

namespace FileManagerStorageConsole
{
    public sealed class ZoneDeleteDialog : Form
    {
        private readonly CheckBox keepData = new CheckBox { Text = "保留底层数据（仅解除纳管）", AutoSize = true, Checked = true };
        private readonly Label warning = ZoneDialogLayout.Caption("");
        private readonly Button submit = ZoneDialogLayout.Button("解除纳管");
        private readonly string zoneName;

        public bool KeepPhysicalData { get; private set; } = true;

        public ZoneDeleteDialog(StorageZone zone)
        {
            if (zone == null) throw new ArgumentNullException(nameof(zone));
            zoneName = DisplayValue(zone.displayName, zone.zoneId);
            ZoneDialogLayout.Configure(this, "移除文件区", new Size(600, 225));

            var layout = ZoneDialogLayout.Table();
            layout.ColumnCount = 2;
            layout.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
            layout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            layout.RowCount = 5;
            for (var i = 0; i < layout.RowCount; i++) layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            AddDetail(layout, 0, "文件区", zoneName);
            AddDetail(layout, 1, "数据源", DisplayValue(zone.datasourceName, zone.datasourceId));
            AddDetail(layout, 2, "物理目录 / 桶名", DisplayValue(zone.physicalName, null));

            keepData.Margin = new Padding(3, 6, 3, 5);
            if (zone.readOnly)
            {
                keepData.Enabled = false;
                keepData.Text += " · 文件区只读";
            }
            layout.Controls.Add(keepData, 0, 3);
            layout.SetColumnSpan(keepData, 2);
            warning.Dock = DockStyle.Fill;
            warning.Padding = new Padding(8);
            layout.Controls.Add(warning, 0, 4);
            layout.SetColumnSpan(warning, 2);
            ZoneDialogLayout.Mount(this, layout, ZoneDialogLayout.Buttons(this, submit));
            ConsoleTheme.ApplyDialog(this);
            Load += (_, __) => UpdateWarning();

            keepData.CheckedChanged += (sender, e) => UpdateWarning();
            submit.Click += (sender, e) => Submit();
            UpdateWarning();
            ActiveControl = keepData;
            ResumeLayout(true);
        }

        private static string DisplayValue(string value, string fallback)
        {
            if (!string.IsNullOrWhiteSpace(value)) return value;
            return string.IsNullOrWhiteSpace(fallback) ? "—" : fallback;
        }

        private static void AddDetail(TableLayoutPanel layout, int row, string title, string value)
        {
            layout.Controls.Add(ZoneDialogLayout.Caption(title), 0, row);
            var detail = new TextBox
            {
                Text = value, ReadOnly = true, Anchor = AnchorStyles.Left | AnchorStyles.Right,
                AccessibleName = title, Margin = new Padding(3, 4, 3, 4)
            };
            ConsoleTheme.SetControlRole(detail, ConsoleControlRole.Mono);
            layout.Controls.Add(detail, 1, row);
        }

        private void UpdateWarning()
        {
            var keep = keepData.Checked;
            warning.Text = keep ? "仅移除管理记录，不删除底层目录或桶中的数据。"
                : "警告：底层目录或桶及其中的数据将永久删除，此操作无法撤销。";
            ZoneDialogLayout.SetStatusStyle(warning, !keep);
            var theme = ConsoleTheme.ThemeFor(this);
            warning.BackColor = keep ? theme.Soft : theme.WarningBackground;
            submit.Text = keep ? "解除纳管" : "永久删除";
            var role = keep ? ConsoleButtonRole.Primary : ConsoleButtonRole.Danger;
            ConsoleTheme.SetButtonRole(submit, role);
            theme.StyleButton(submit, role);
        }

        private void Submit()
        {
            var keep = keepData.Checked;
            if (!keep && MessageBox.Show(this, "将永久删除文件区“" + zoneName + "”的底层数据。\r\n\r\n此操作无法撤销，确定要继续吗？",
                    "确认永久删除", MessageBoxButtons.YesNo, MessageBoxIcon.Warning,
                    MessageBoxDefaultButton.Button2) != DialogResult.Yes)
                return;

            KeepPhysicalData = keep;
            DialogResult = DialogResult.OK;
        }
    }
}
