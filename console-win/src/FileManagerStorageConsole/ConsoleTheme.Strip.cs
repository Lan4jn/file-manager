using System;
using System.Drawing;
using System.Windows.Forms;

namespace FileManagerStorageConsole
{
    internal sealed partial class ConsoleTheme
    {
        internal void StyleStrip(ToolStrip strip)
        {
            StyleFor(strip).Theme = this;
            strip.Font = UiFont;
            strip.BackColor = strip is ToolStripDropDown ? Paper : strip is MenuStrip ? Soft : Face;
            strip.ForeColor = strip is StatusStrip ? Muted : Ink;
            strip.Renderer = new FlatStripRenderer(this);
            if (strip is ToolStripDropDownMenu popup) popup.ShowImageMargin = true;
            foreach (ToolStripItem item in strip.Items) StyleStripItem(item, strip.ForeColor);
        }

        private void StyleStripItem(ToolStripItem item, Color foreground)
        {
            item.Font = UiFont;
            item.ForeColor = foreground;
            if (item is ToolStripMenuItem menuItem && menuItem.HasDropDownItems) StyleStrip(menuItem.DropDown);
            else if (item is ToolStripDropDownItem dropItem && dropItem.HasDropDownItems) StyleStrip(dropItem.DropDown);
        }

        private sealed class FlatStripRenderer : ToolStripProfessionalRenderer
        {
            private readonly ConsoleTheme theme;

            internal FlatStripRenderer(ConsoleTheme theme) { this.theme = theme; RoundedEdges = false; }

            protected override void OnRenderToolStripBackground(ToolStripRenderEventArgs e)
            {
                Fill(e.Graphics, e.AffectedBounds, e.ToolStrip.BackColor);
            }

            protected override void OnRenderToolStripBorder(ToolStripRenderEventArgs e)
            {
                var bounds = e.ToolStrip.ClientRectangle;
                if (bounds.Width <= 1 || bounds.Height <= 1) return;
                using (var pen = new Pen(theme.Line))
                {
                    if (e.ToolStrip is ToolStripDropDown)
                        e.Graphics.DrawRectangle(pen, 0, 0, bounds.Width - 1, bounds.Height - 1);
                    else
                    {
                        int y = e.ToolStrip is StatusStrip ? 0 : bounds.Height - 1;
                        e.Graphics.DrawLine(pen, 0, y, bounds.Width - 1, y);
                    }
                }
            }

            protected override void OnRenderImageMargin(ToolStripRenderEventArgs e) =>
                Fill(e.Graphics, e.AffectedBounds, e.ToolStrip.BackColor);

            protected override void OnRenderMenuItemBackground(ToolStripItemRenderEventArgs e) => PaintItem(e);
            protected override void OnRenderButtonBackground(ToolStripItemRenderEventArgs e) =>
                PaintItem(e, ((ToolStripButton)e.Item).Checked);
            protected override void OnRenderDropDownButtonBackground(ToolStripItemRenderEventArgs e) => PaintItem(e);
            protected override void OnRenderOverflowButtonBackground(ToolStripItemRenderEventArgs e)
            {
                PaintItem(e);
                int x = e.Item.Width / 2, y = e.Item.Height / 2;
                using (var brush = new SolidBrush(theme.Ink))
                    e.Graphics.FillPolygon(brush, new[] { new Point(x - 3, y - 1), new Point(x + 3, y - 1), new Point(x, y + 3) });
            }

            protected override void OnRenderSplitButtonBackground(ToolStripItemRenderEventArgs e)
            {
                PaintItem(e);
                var split = (ToolStripSplitButton)e.Item;
                if (split.Selected || split.Pressed)
                {
                    var bounds = split.SplitterBounds;
                    using (var pen = new Pen(theme.Line))
                        e.Graphics.DrawLine(pen, bounds.X, bounds.Top, bounds.X, bounds.Bottom);
                }
                DrawArrow(new ToolStripArrowRenderEventArgs(e.Graphics, split, split.DropDownButtonBounds,
                    split.Enabled ? theme.Ink : theme.Hint, ArrowDirection.Down));
            }

            private void PaintItem(ToolStripItemRenderEventArgs e, bool isChecked = false)
            {
                var item = e.Item;
                if (!item.Enabled || !(item.Pressed || item.Selected || isChecked)) return;
                var bounds = new Rectangle(Point.Empty, item.Size);
                if (bounds.Width <= 1 || bounds.Height <= 1) return;
                Fill(e.Graphics, bounds, item.Pressed || isChecked ? theme.Selection : theme.Hover);
                using (var pen = new Pen(item.Pressed || isChecked ? theme.Accent : theme.Edge))
                    e.Graphics.DrawRectangle(pen, 0, 0, bounds.Width - 1, bounds.Height - 1);
            }

            protected override void OnRenderItemText(ToolStripItemTextRenderEventArgs e)
            {
                e.TextColor = e.Item.Enabled ? e.Item.ForeColor : theme.Hint;
                base.OnRenderItemText(e);
            }

            protected override void OnRenderArrow(ToolStripArrowRenderEventArgs e)
            {
                e.ArrowColor = e.Item.Enabled ? theme.Ink : theme.Hint;
                base.OnRenderArrow(e);
            }

            protected override void OnRenderSeparator(ToolStripSeparatorRenderEventArgs e)
            {
                int x = e.Item.Width / 2, y = e.Item.Height / 2;
                using (var pen = new Pen(theme.Line))
                {
                    if (e.Vertical) e.Graphics.DrawLine(pen, x, 2, x, Math.Max(2, e.Item.Height - 3));
                    else e.Graphics.DrawLine(pen, 2, y, Math.Max(2, e.Item.Width - 3), y);
                }
            }

            protected override void OnRenderItemCheck(ToolStripItemImageRenderEventArgs e)
            {
                var bounds = e.ImageRectangle;
                int x = bounds.Left + bounds.Width / 2, y = bounds.Top + bounds.Height / 2;
                using (var pen = new Pen(e.Item.Enabled ? theme.Accent : theme.Hint, 2))
                    e.Graphics.DrawLines(pen, new[] { new Point(x - 4, y), new Point(x - 1, y + 3), new Point(x + 4, y - 3) });
            }

            protected override void OnRenderGrip(ToolStripGripRenderEventArgs e)
            {
                var bounds = e.GripBounds;
                using (var pen = new Pen(theme.Edge))
                {
                    if (e.GripDisplayStyle == ToolStripGripDisplayStyle.Vertical)
                        e.Graphics.DrawLine(pen, bounds.X + bounds.Width / 2, bounds.Top + 3,
                            bounds.X + bounds.Width / 2, bounds.Bottom - 3);
                    else e.Graphics.DrawLine(pen, bounds.Left + 3, bounds.Y + bounds.Height / 2,
                        bounds.Right - 3, bounds.Y + bounds.Height / 2);
                }
            }

            protected override void OnRenderToolStripStatusLabelBackground(ToolStripItemRenderEventArgs e)
            {
                var label = (ToolStripStatusLabel)e.Item;
                var bounds = new Rectangle(Point.Empty, label.Size);
                var sides = label.BorderSides;
                if (sides == ToolStripStatusLabelBorderSides.None || bounds.Width <= 1 || bounds.Height <= 1) return;
                using (var pen = new Pen(theme.Line))
                {
                    if ((sides & ToolStripStatusLabelBorderSides.Top) != 0)
                        e.Graphics.DrawLine(pen, 0, 0, bounds.Width - 1, 0);
                    if ((sides & ToolStripStatusLabelBorderSides.Bottom) != 0)
                        e.Graphics.DrawLine(pen, 0, bounds.Height - 1, bounds.Width - 1, bounds.Height - 1);
                    if ((sides & ToolStripStatusLabelBorderSides.Left) != 0)
                        e.Graphics.DrawLine(pen, 0, 0, 0, bounds.Height - 1);
                    if ((sides & ToolStripStatusLabelBorderSides.Right) != 0)
                        e.Graphics.DrawLine(pen, bounds.Width - 1, 0, bounds.Width - 1, bounds.Height - 1);
                }
            }

            protected override void OnRenderStatusStripSizingGrip(ToolStripRenderEventArgs e)
            {
                var bounds = e.ToolStrip.ClientRectangle;
                bool rtl = e.ToolStrip.RightToLeft == RightToLeft.Yes;
                using (var pen = new Pen(theme.Edge))
                    for (int size = 3; size <= 11; size += 4)
                        e.Graphics.DrawLine(pen, rtl ? 2 : bounds.Right - 3, bounds.Bottom - size - 2,
                            rtl ? size + 2 : bounds.Right - size - 3, bounds.Bottom - 2);
            }
        }

        private static void Fill(Graphics graphics, Rectangle bounds, Color color)
        {
            using (var brush = new SolidBrush(color)) graphics.FillRectangle(brush, bounds);
        }
    }
}
