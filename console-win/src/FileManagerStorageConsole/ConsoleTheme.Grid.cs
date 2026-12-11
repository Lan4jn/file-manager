using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Reflection;
using System.Runtime.CompilerServices;
using System.Windows.Forms;

namespace FileManagerStorageConsole
{
    internal sealed partial class ConsoleTheme
    {
        private sealed class CellMark
        {
            internal Color Status;
            internal double Capacity = double.NaN;
        }

        private sealed class ColumnScale
        {
            internal int Dpi = 96;
        }

        private static readonly ConditionalWeakTable<DataGridViewColumn, ColumnScale> ColumnDpis =
            new ConditionalWeakTable<DataGridViewColumn, ColumnScale>();
        private static readonly ConditionalWeakTable<DataGridViewCell, CellMark> CellMarks =
            new ConditionalWeakTable<DataGridViewCell, CellMark>();
        private static readonly PropertyInfo GridDoubleBuffered = typeof(DataGridView).GetProperty(
            "DoubleBuffered", BindingFlags.Instance | BindingFlags.NonPublic);

        internal void StyleGrid(DataGridView grid)
        {
            StyleFor(grid).Theme = this;
            grid.Font = UiFont;
            grid.BackColor = Paper;
            grid.ForeColor = Ink;
            grid.BackgroundColor = Paper;
            grid.GridColor = Line;
            grid.BorderStyle = BorderStyle.None;
            grid.CellBorderStyle = DataGridViewCellBorderStyle.Single;
            grid.ColumnHeadersBorderStyle = DataGridViewHeaderBorderStyle.Single;
            grid.EnableHeadersVisualStyles = false;
            grid.AutoSizeRowsMode = DataGridViewAutoSizeRowsMode.None;
            grid.ColumnHeadersHeightSizeMode = DataGridViewColumnHeadersHeightSizeMode.DisableResizing;
            grid.AllowUserToResizeRows = false;
            GridDoubleBuffered.SetValue(grid, true, null);
            UpdateGridMetrics(grid, EventArgs.Empty);

            var header = grid.ColumnHeadersDefaultCellStyle;
            header.Font = UiFont;
            header.BackColor = Face;
            header.ForeColor = Muted;
            header.SelectionBackColor = Face;
            header.SelectionForeColor = Ink;
            var rowHeader = grid.RowHeadersDefaultCellStyle;
            rowHeader.Font = UiFont;
            rowHeader.BackColor = Soft;
            rowHeader.ForeColor = Muted;
            rowHeader.SelectionBackColor = Selection;
            rowHeader.SelectionForeColor = Ink;
            var cell = grid.DefaultCellStyle;
            cell.Font = UiFont;
            cell.BackColor = Paper;
            cell.ForeColor = Ink;
            cell.SelectionBackColor = Selection;
            cell.SelectionForeColor = Ink;
            cell.WrapMode = DataGridViewTriState.False;
            var alternate = grid.AlternatingRowsDefaultCellStyle;
            alternate.BackColor = AlternateRow;
            alternate.ForeColor = Ink;
            alternate.SelectionBackColor = Selection;
            alternate.SelectionForeColor = Ink;

            grid.HandleCreated -= UpdateGridMetrics;
            grid.HandleCreated += UpdateGridMetrics;
            grid.DpiChangedAfterParent -= UpdateGridMetrics;
            grid.DpiChangedAfterParent += UpdateGridMetrics;
            grid.ColumnAdded -= UpdateNewColumnWidth;
            grid.ColumnAdded += UpdateNewColumnWidth;
            grid.CellPainting -= PaintGridCell;
            grid.CellPainting += PaintGridCell;
            grid.Invalidate();
        }

        private static void UpdateGridMetrics(object sender, EventArgs e)
        {
            var grid = (DataGridView)sender;
            int dpi = grid.DeviceDpi;
            int rowHeight = Scale(26, dpi);
            grid.ColumnHeadersHeight = Scale(25, dpi);
            grid.RowTemplate.Height = rowHeight;
            for (int i = 0; i < grid.Rows.Count; i++)
                if (grid.Rows.SharedRow(i).Height != rowHeight) grid.Rows[i].Height = rowHeight;
            grid.DefaultCellStyle.Padding = new Padding(Scale(6, dpi), 0, Scale(5, dpi), 0);
            grid.ColumnHeadersDefaultCellStyle.Padding = new Padding(Scale(6, dpi), 0, Scale(5, dpi), 0);
            foreach (DataGridViewColumn column in grid.Columns) UpdateColumnWidth(column, dpi);
        }

        private static void UpdateNewColumnWidth(object sender, DataGridViewColumnEventArgs e) =>
            UpdateColumnWidth(e.Column, ((DataGridView)sender).DeviceDpi);

        private static void UpdateColumnWidth(DataGridViewColumn column, int dpi)
        {
            if (column.InheritedAutoSizeMode != DataGridViewAutoSizeColumnMode.None) return;
            var state = ColumnDpis.GetValue(column, _ => new ColumnScale());
            int previous = state.Dpi;
            if (previous == dpi) return;
            int width = Math.Min(65536, (column.Width * dpi + previous / 2) / previous);
            int minimum = Math.Max(2, Math.Min(65536, (column.MinimumWidth * dpi + previous / 2) / previous));
            state.Dpi = dpi;
            column.MinimumWidth = minimum;
            column.Width = Math.Max(minimum, width);
        }

        internal static void SetCellStatus(DataGridViewCell cell, Color color)
        {
            var mark = CellMarks.GetValue(cell, _ => new CellMark());
            mark.Status = color;
            InvalidateCell(cell);
        }

        internal static void SetCellCapacity(DataGridViewCell cell, double fraction)
        {
            var mark = CellMarks.GetValue(cell, _ => new CellMark());
            mark.Capacity = Math.Max(0, Math.Min(1, fraction));
            InvalidateCell(cell);
        }

        private static void InvalidateCell(DataGridViewCell cell)
        {
            if (cell.RowIndex >= 0 && cell.ColumnIndex >= 0 && cell.DataGridView?.IsHandleCreated == true)
                cell.DataGridView.InvalidateCell(cell);
        }

        private static void PaintGridCell(object sender, DataGridViewCellPaintingEventArgs e)
        {
            if (e.RowIndex < 0 || e.ColumnIndex < 0) return;
            var grid = (DataGridView)sender;
            var cell = grid.Rows.SharedRow(e.RowIndex).Cells[e.ColumnIndex];
            var theme = ThemeFor(grid);
            bool selected = (e.State & DataGridViewElementStates.Selected) != 0;
            bool leftEdge = selected && e.ColumnIndex ==
                grid.Columns.GetFirstColumn(DataGridViewElementStates.Displayed)?.Index;
            bool marked = CellMarks.TryGetValue(cell, out var mark) &&
                (!mark.Status.IsEmpty || !double.IsNaN(mark.Capacity));
            if (!leftEdge && !marked) return;

            e.Paint(e.ClipBounds, marked ? e.PaintParts & ~DataGridViewPaintParts.ContentForeground : e.PaintParts);
            var state = e.Graphics.Save();
            try
            {
                e.Graphics.SetClip(Rectangle.Intersect(e.ClipBounds, e.CellBounds), CombineMode.Intersect);
                if (leftEdge)
                {
                    // The display rectangle omits the one-pixel native grid edge.
                    var display = grid.GetCellDisplayRectangle(e.ColumnIndex, e.RowIndex, true);
                    var edge = Rectangle.Intersect(Rectangle.Inflate(display, 1, 0), e.CellBounds);
                    int width = Math.Min(Scale(2, grid.DeviceDpi), edge.Width);
                    int x = grid.RightToLeft == RightToLeft.Yes ? edge.Right - width : edge.Left;
                    if (width > 0 && edge.Height > 1)
                        Fill(e.Graphics, new Rectangle(x, edge.Top, width, edge.Height - 1), theme.Accent);
                }
                if (marked) theme.PaintMarkedValue(grid, e, mark, selected);
            }
            finally { e.Graphics.Restore(state); }
            e.Handled = true;
        }

        private void PaintMarkedValue(DataGridView grid, DataGridViewCellPaintingEventArgs e, CellMark mark, bool selected)
        {
            var bounds = e.CellBounds;
            var graphics = e.Graphics;
            int dpi = grid.DeviceDpi;
            var padding = e.CellStyle.Padding;
            var text = Rectangle.FromLTRB(bounds.Left + padding.Left, bounds.Top,
                bounds.Right - padding.Right - 1, bounds.Bottom - 1);
            if (!mark.Status.IsEmpty)
            {
                int size = Scale(7, dpi);
                var smoothing = graphics.SmoothingMode;
                graphics.SmoothingMode = SmoothingMode.AntiAlias;
                using (var brush = new SolidBrush(mark.Status))
                    graphics.FillEllipse(brush, text.Left, bounds.Top + (bounds.Height - size) / 2, size, size);
                graphics.SmoothingMode = smoothing;
                int inset = size + Scale(5, dpi);
                text.X += inset;
                text.Width -= inset;
            }
            if (!double.IsNaN(mark.Capacity) && text.Width >= Scale(30, dpi))
            {
                int height = Scale(6, dpi);
                int width = Math.Min(Scale(48, dpi), text.Width / 3);
                var bar = new Rectangle(text.Right - width, bounds.Top + (bounds.Height - height) / 2, width, height);
                Fill(graphics, bar, Line);
                bar.Width = (int)Math.Round(width * mark.Capacity);
                if (bar.Width > 0) Fill(graphics, bar, Teal);
                text.Width -= width + Scale(5, dpi);
            }
            if (text.Width > 0)
            {
                var align = e.CellStyle.Alignment;
                var flags = TextFormatFlags.NoPadding | TextFormatFlags.NoPrefix | TextFormatFlags.SingleLine |
                    TextFormatFlags.EndEllipsis | TextFormatFlags.VerticalCenter | TextFormatFlags.PreserveGraphicsClipping;
                if (align == DataGridViewContentAlignment.MiddleRight || align == DataGridViewContentAlignment.TopRight ||
                    align == DataGridViewContentAlignment.BottomRight) flags |= TextFormatFlags.Right;
                else if (align == DataGridViewContentAlignment.MiddleCenter || align == DataGridViewContentAlignment.TopCenter ||
                    align == DataGridViewContentAlignment.BottomCenter) flags |= TextFormatFlags.HorizontalCenter;
                TextRenderer.DrawText(graphics, Convert.ToString(e.FormattedValue), e.CellStyle.Font ?? UiFont,
                    text, selected ? e.CellStyle.SelectionForeColor : e.CellStyle.ForeColor, flags);
            }
        }
    }
}
