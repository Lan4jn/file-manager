using System;
using System.Collections.Generic;
using System.Drawing;
using System.Windows.Forms;

namespace FileManagerStorageConsole
{
    public sealed class ZoneCreateDialog : Form
    {
        private readonly ComboBox source = new ComboBox { DropDownStyle = ComboBoxStyle.DropDownList, AccessibleName = "数据源" };
        private readonly TextBox name = new TextBox { MaxLength = 128, AccessibleName = "展示名称" };
        private readonly TextBox physicalName = new TextBox { MaxLength = 255, AccessibleName = "物理目录或桶名" };
        private readonly TextBox description = new TextBox
        {
            MaxLength = 500, Multiline = true, ScrollBars = ScrollBars.Vertical, Height = 66, AccessibleName = "描述"
        };
        private readonly CheckBox readOnly = new CheckBox { Text = "设为只读文件区", AutoSize = true };
        private readonly Label physicalTitle = ZoneDialogLayout.Caption("物理名称（可选）");
        private readonly Label physicalHint = ZoneDialogLayout.Caption("");
        private readonly Button submit = ZoneDialogLayout.Button("创建");

        public Dictionary<string, object> Payload { get; private set; }

        public ZoneCreateDialog(IEnumerable<StorageDatasource> sources, string preferredSourceId = null)
        {
            ZoneDialogLayout.Configure(this, "新建文件区", new Size(580, 350));

            var layout = ZoneDialogLayout.Table();
            layout.ColumnCount = 2;
            layout.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
            layout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            layout.RowCount = 6;
            for (var i = 0; i < layout.RowCount; i++) layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            AddField(layout, 0, ZoneDialogLayout.Caption("数据源"), source);
            AddField(layout, 1, ZoneDialogLayout.Caption("展示名称"), name);
            AddField(layout, 2, physicalTitle, physicalName);
            layout.Controls.Add(physicalHint, 1, 3);
            AddField(layout, 4, ZoneDialogLayout.Caption("描述（可选）"), description);
            layout.Controls.Add(readOnly, 1, 5);
            ConsoleTheme.SetControlRole(physicalName, ConsoleControlRole.Mono);
            ConsoleTheme.SetControlRole(physicalHint, ConsoleControlRole.Muted);
            ZoneDialogLayout.Mount(this, layout, ZoneDialogLayout.Buttons(this, submit));

            var preferredIndex = -1;
            foreach (var item in sources ?? Array.Empty<StorageDatasource>())
            {
                if (item == null || !item.enabled || item.readOnly || string.IsNullOrWhiteSpace(item.id)) continue;
                var index = source.Items.Add(new DatasourceChoice(item));
                if (string.Equals(item.id, preferredSourceId, StringComparison.Ordinal)) preferredIndex = index;
            }

            source.Enabled = source.Items.Count > 0;
            if (source.Enabled) source.SelectedIndex = preferredIndex >= 0 ? preferredIndex : 0;
            source.SelectedIndexChanged += (sender, e) => UpdateState();
            name.TextChanged += (sender, e) => UpdateState();
            submit.Click += (sender, e) => Submit();
            UpdateState();
            ActiveControl = name;
            ConsoleTheme.ApplyDialog(this);
            ResumeLayout(true);
        }

        private static void AddField(TableLayoutPanel layout, int row, Label caption, Control field)
        {
            layout.Controls.Add(caption, 0, row);
            field.Anchor = AnchorStyles.Left | AnchorStyles.Right;
            field.Margin = new Padding(3, 4, 3, 4);
            layout.Controls.Add(field, 1, row);
        }

        private void UpdateState()
        {
            var choice = source.SelectedItem as DatasourceChoice;
            physicalTitle.Text = choice == null ? "物理名称（可选）"
                : choice.Source.type == "MINIO" ? "桶名（可选）" : "物理目录（可选）";
            physicalHint.Text = choice == null ? "没有已启用且可写的数据源。"
                : "留空时由服务端自动生成名称。";
            submit.Enabled = choice != null && !string.IsNullOrWhiteSpace(name.Text);
        }

        private void Submit()
        {
            var choice = source.SelectedItem as DatasourceChoice;
            if (choice == null || string.IsNullOrWhiteSpace(name.Text)) return;
            Payload = PayloadBuilder.BuildZonePayload(choice.Source.id, name.Text, physicalName.Text,
                description.Text, readOnly.Checked);
            DialogResult = DialogResult.OK;
        }

        private sealed class DatasourceChoice
        {
            public StorageDatasource Source { get; }

            public DatasourceChoice(StorageDatasource source) { Source = source; }

            public override string ToString()
            {
                var type = Source.type;
                if (type == "FS") type = "本地文件系统";
                else if (type == "LOCAL_ENCRYPTED") type = "本地加密存储";
                else if (type == "MINIO") type = "MinIO";
                var title = string.IsNullOrWhiteSpace(Source.name) ? Source.id : Source.name;
                return string.IsNullOrWhiteSpace(type) ? title : title + "（" + type + "）";
            }
        }
    }

    internal static class ZoneDialogLayout
    {
        internal static void Configure(Form dialog, string title, Size size, bool resizable = false)
        {
            dialog.SuspendLayout();
            dialog.AutoScaleDimensions = new SizeF(96F, 96F);
            dialog.AutoScaleMode = AutoScaleMode.Dpi;
            dialog.Font = ConsoleTheme.UiFont;
            dialog.Text = title;
            dialog.StartPosition = FormStartPosition.CenterParent;
            dialog.FormBorderStyle = resizable ? FormBorderStyle.Sizable : FormBorderStyle.FixedDialog;
            dialog.ClientSize = size;
            dialog.MinimizeBox = false;
            dialog.MaximizeBox = resizable;
            dialog.ShowInTaskbar = false;
        }

        internal static TableLayoutPanel Table()
        {
            return new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 1 };
        }

        internal static void Mount(Form dialog, Control body, Panel footer)
        {
            dialog.ShowIcon = false;
            body.Padding = new Padding(ConsoleTheme.DialogBodyPadding);
            dialog.Controls.Add(body);
            dialog.Controls.Add(footer);
        }

        internal static void SetStatusStyle(Label label, bool error)
        {
            ConsoleTheme.SetControlRole(label, error ? ConsoleControlRole.Danger : ConsoleControlRole.Muted);
            var theme = ConsoleTheme.ThemeFor(label);
            label.ForeColor = error ? theme.Error : theme.Muted;
        }

        internal static Label Caption(string text)
        {
            return new Label { Text = text, AutoSize = true, Anchor = AnchorStyles.Left, UseMnemonic = false };
        }

        internal static Button Button(string text)
        {
            return new ConsoleButton
            {
                Text = text, AutoSize = true, AutoSizeMode = AutoSizeMode.GrowAndShrink,
                MinimumSize = new Size(68, 24), Padding = new Padding(6, 0, 6, 0)
            };
        }

        internal static Panel Buttons(Form dialog, Button submit)
        {
            var cancel = Button("取消");
            cancel.DialogResult = DialogResult.Cancel;
            dialog.AcceptButton = submit;
            dialog.CancelButton = cancel;
            ConsoleTheme.SetButtonRole(submit, ConsoleButtonRole.Primary);
            return Footer(null, submit, cancel);
        }

        internal static Panel Footer(Button[] left, params Button[] right)
        {
            var footer = new Panel
            {
                Dock = DockStyle.Bottom, Height = ConsoleTheme.DialogFooterHeight,
                Padding = new Padding(10, 1, 10, 0), AccessibleName = "对话框操作栏"
            };
            ConsoleTheme.SetControlRole(footer, ConsoleControlRole.Face);
            footer.Paint += (sender, e) =>
            {
                using (var line = new Pen(ConsoleTheme.ThemeFor(footer).Line))
                    e.Graphics.DrawLine(line, 0, 0, footer.ClientSize.Width, 0);
            };
            if (left != null) footer.Controls.Add(FooterGroup(false, left));
            footer.Controls.Add(FooterGroup(true, right));
            return footer;
        }

        private static FlowLayoutPanel FooterGroup(bool right, Button[] buttons)
        {
            var group = new FlowLayoutPanel
            {
                AutoSize = true, AutoSizeMode = AutoSizeMode.GrowAndShrink,
                Dock = right ? DockStyle.Right : DockStyle.Left, WrapContents = false,
                FlowDirection = right ? FlowDirection.RightToLeft : FlowDirection.LeftToRight,
                Padding = new Padding(0, 7, 0, 0), TabStop = false
            };
            for (int i = 0; i < buttons.Length; i++)
            {
                buttons[i].MinimumSize = new Size(68, 24);
                buttons[i].Margin = new Padding(3, 1, 3, 0);
                buttons[i].TabIndex = i;
                group.Controls.Add(buttons[i]);
            }
            return group;
        }
    }
}
