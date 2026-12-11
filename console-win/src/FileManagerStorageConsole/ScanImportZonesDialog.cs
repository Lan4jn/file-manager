using System;
using System.Collections.Generic;
using System.Drawing;
using System.Windows.Forms;

namespace FileManagerStorageConsole
{
    public sealed class ScanImportZonesDialog : Form
    {
        private const string SelectedColumn = "selected";
        private const string DisplayColumn = "displayName";
        private const string DescriptionColumn = "description";
        private const string ReadOnlyColumn = "readOnly";
        private readonly DataGridView grid = new DataGridView
        {
            Dock = DockStyle.Fill,
            BorderStyle = BorderStyle.FixedSingle,
            AllowUserToAddRows = false,
            AllowUserToDeleteRows = false,
            AllowUserToResizeRows = false,
            AutoSizeColumnsMode = DataGridViewAutoSizeColumnsMode.Fill,
            ColumnHeadersHeightSizeMode = DataGridViewColumnHeadersHeightSizeMode.AutoSize,
            EditMode = DataGridViewEditMode.EditOnEnter,
            RowHeadersVisible = false,
            MultiSelect = false,
            SelectionMode = DataGridViewSelectionMode.CellSelect,
            AccessibleName = "扫描到的文件区"
        };
        private readonly Button submit = ZoneDialogLayout.Button("导入");
        private readonly Label hint = ZoneDialogLayout.Caption("");

        public Dictionary<string, object> Payload { get; private set; }

        public ScanImportZonesDialog(IEnumerable<ScannedZone> zones)
        {
            ZoneDialogLayout.Configure(this, "导入扫描到的文件区", new Size(880, 470), resizable: true);
            MinimumSize = new Size(700, 340);
            ConfigureGrid();
            foreach (var zone in zones ?? Array.Empty<ScannedZone>())
            {
                if (zone == null || string.IsNullOrEmpty(zone.physicalName)) continue;
                AddZone(zone);
            }

            var hasAvailable = false;
            foreach (DataGridViewRow row in grid.Rows)
                if (!row.ReadOnly) { hasAvailable = true; break; }
            hint.Text = grid.Rows.Count == 0 ? "未发现可显示的物理目录或桶。"
                : hasAvailable ? "勾选要导入的目录或桶，可修改展示名称、描述和只读状态。"
                : "扫描结果均已纳管，无需再次导入。";
            hint.Margin = new Padding(0, 0, 0, 6);
            ConsoleTheme.SetControlRole(hint, ConsoleControlRole.Muted);

            var layout = ZoneDialogLayout.Table();
            layout.RowCount = 2;
            layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            layout.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            layout.Controls.Add(hint, 0, 0);
            grid.Margin = Padding.Empty;
            layout.Controls.Add(grid, 0, 1);
            ZoneDialogLayout.Mount(this, layout, ZoneDialogLayout.Buttons(this, submit));
            ConsoleTheme.ApplyDialog(this);
            ApplyImportedRowStyle();
            Load += (_, __) => ApplyImportedRowStyle();

            grid.CurrentCellDirtyStateChanged += (sender, e) =>
            {
                // 即时提交复选框，避免要先切换单元格才能按“导入”。
                if (grid.IsCurrentCellDirty && grid.CurrentCell is DataGridViewCheckBoxCell)
                    grid.CommitEdit(DataGridViewDataErrorContexts.Commit);
            };
            grid.CellValueChanged += (sender, e) =>
            {
                if (e.RowIndex >= 0 && e.ColumnIndex == grid.Columns[SelectedColumn].Index)
                    UpdateSelectionState();
            };
            submit.Click += (sender, e) => Submit();
            UpdateSelectionState();
            ResumeLayout(true);
        }

        private void ConfigureGrid()
        {
            grid.Columns.Add(CheckColumn(SelectedColumn, "导入"));
            grid.Columns.Add(TextColumn("physicalName", "物理目录 / 桶名", 32, true));
            grid.Columns["physicalName"].DefaultCellStyle.Font = ConsoleTheme.MonoFont;
            grid.Columns.Add(TextColumn(DisplayColumn, "展示名称", 29, false, 128));
            grid.Columns.Add(TextColumn(DescriptionColumn, "描述", 29, false, 500));
            grid.Columns.Add(CheckColumn(ReadOnlyColumn, "只读"));
            grid.Columns.Add(TextColumn("status", "状态", 12, true));
        }

        private static DataGridViewCheckBoxColumn CheckColumn(string name, string title)
        {
            return new DataGridViewCheckBoxColumn
            {
                Name = name, HeaderText = title, ThreeState = false,
                AutoSizeMode = DataGridViewAutoSizeColumnMode.ColumnHeader,
                SortMode = DataGridViewColumnSortMode.NotSortable
            };
        }

        private static DataGridViewTextBoxColumn TextColumn(string name, string title, int weight, bool readOnly,
            int maxLength = 32767)
        {
            return new DataGridViewTextBoxColumn
            {
                Name = name, HeaderText = title, FillWeight = weight, ReadOnly = readOnly,
                MaxInputLength = maxLength, MinimumWidth = 64, SortMode = DataGridViewColumnSortMode.NotSortable
            };
        }

        private void AddZone(ScannedZone zone)
        {
            var displayName = string.IsNullOrWhiteSpace(zone.suggestedName) ? zone.physicalName : zone.suggestedName;
            var index = grid.Rows.Add(false, zone.physicalName, displayName, "", false,
                zone.alreadyImported ? "已纳管" : "未纳管");
            var row = grid.Rows[index];
            row.Tag = zone;
            if (!zone.alreadyImported) return;

            row.ReadOnly = true;
        }

        private void ApplyImportedRowStyle()
        {
            var theme = ConsoleTheme.ThemeFor(grid);
            foreach (DataGridViewRow row in grid.Rows)
            {
                if (!row.ReadOnly) continue;
                row.DefaultCellStyle.BackColor = theme.Soft;
                row.DefaultCellStyle.ForeColor = theme.Muted;
                row.DefaultCellStyle.SelectionBackColor = theme.Soft;
                row.DefaultCellStyle.SelectionForeColor = theme.Muted;
            }
        }

        private static bool IsSelected(DataGridViewRow row)
        {
            return !row.ReadOnly && Equals(row.Cells[SelectedColumn].Value, true);
        }

        private void UpdateSelectionState()
        {
            foreach (DataGridViewRow row in grid.Rows)
            {
                if (!IsSelected(row)) continue;
                submit.Enabled = true;
                return;
            }
            submit.Enabled = false;
        }

        private void Submit()
        {
            // “只读”和文本编辑也可能仍在编辑状态，不要只读取之前的单元格值。
            if (!grid.EndEdit()) return;
            var selected = new List<ImportZoneInput>();
            foreach (DataGridViewRow row in grid.Rows)
            {
                if (!IsSelected(row)) continue;
                var zone = (ScannedZone)row.Tag;
                selected.Add(new ImportZoneInput
                {
                    PhysicalName = zone.physicalName,
                    SuggestedName = zone.suggestedName,
                    DisplayName = row.Cells[DisplayColumn].Value as string,
                    Description = row.Cells[DescriptionColumn].Value as string,
                    ReadOnly = Equals(row.Cells[ReadOnlyColumn].Value, true),
                    AlreadyImported = zone.alreadyImported
                });
            }
            if (selected.Count == 0) return;
            Payload = PayloadBuilder.BuildImportPayload(selected);
            DialogResult = DialogResult.OK;
        }
    }
}
