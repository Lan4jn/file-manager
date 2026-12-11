using System;
using System.Drawing;
using System.Runtime.InteropServices;
using System.Windows.Forms;

namespace FileManagerStorageConsole
{
    // Native tabs own layout, selection, keyboard navigation and accessibility. Only painting is custom.
    internal sealed class ConsoleTabControl : TabControl
    {
        private Size logicalItemSize;
        private Size lastDeviceItemSize;

        internal ConsoleTabControl()
        {
            SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint |
                ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw, true);
        }

        protected override void OnHandleCreated(EventArgs e)
        {
            base.OnHandleCreated(e);
            ScaleFixedItems();
        }

        protected override void ScaleControl(SizeF factor, BoundsSpecified specified)
        {
            base.ScaleControl(factor, specified);
            ScaleFixedItems();
        }

        protected override void OnDpiChangedAfterParent(EventArgs e)
        {
            base.OnDpiChangedAfterParent(e);
            ScaleFixedItems();
        }

        private void ScaleFixedItems()
        {
            if (SizeMode != TabSizeMode.Fixed) return;
            var current = ItemSize;
            if (current != lastDeviceItemSize) logicalItemSize = current;
            if (logicalItemSize.Width <= 0 || logicalItemSize.Height <= 0) return;
            lastDeviceItemSize = new Size(ConsoleTheme.Scale(logicalItemSize.Width, DeviceDpi),
                ConsoleTheme.Scale(logicalItemSize.Height, DeviceDpi));
            if (current != lastDeviceItemSize) ItemSize = lastDeviceItemSize;
        }

        protected override void OnPaintBackground(PaintEventArgs e) { }

        protected override void OnPaint(PaintEventArgs e)
        {
            ConsoleTheme.ThemeFor(this).PaintTabCanvas(this, e.Graphics, Focused && ShowFocusCues);
            base.OnPaint(e);
        }

        protected override void OnGotFocus(EventArgs e) { base.OnGotFocus(e); Invalidate(); }
        protected override void OnLostFocus(EventArgs e) { base.OnLostFocus(e); Invalidate(); }
    }

    internal sealed class ConsoleButton : Button
    {
        protected override void OnPaint(PaintEventArgs e)
        {
            var theme = ConsoleTheme.ThemeFor(this);
            if (Enabled || !theme.IsDark || FlatStyle != FlatStyle.Flat)
            {
                base.OnPaint(e);
                return;
            }

            var bounds = ClientRectangle;
            if (bounds.Width <= 1 || bounds.Height <= 1) return;
            using (var brush = new SolidBrush(BackColor)) e.Graphics.FillRectangle(brush, bounds);
            using (var pen = new Pen(theme.Line))
                e.Graphics.DrawRectangle(pen, 0, 0, bounds.Width - 1, bounds.Height - 1);

            var content = Rectangle.FromLTRB(Padding.Left + 2, Padding.Top + 1,
                bounds.Right - Padding.Right - 2, bounds.Bottom - Padding.Bottom - 1);
            if (content.Width <= 0 || content.Height <= 0) return;
            var flags = TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine |
                TextFormatFlags.EndEllipsis | TextFormatFlags.PreserveGraphicsClipping;
            if (!UseMnemonic) flags |= TextFormatFlags.NoPrefix;
            else if (!ShowKeyboardCues) flags |= TextFormatFlags.HidePrefix;

            if (Image != null)
            {
                int gap = string.IsNullOrEmpty(Text) ? 0 : 3;
                int textWidth = gap == 0 ? 0 : TextRenderer.MeasureText(e.Graphics, Text, Font, content.Size, flags).Width;
                int width = Math.Min(content.Width, Image.Width + gap + textWidth);
                int x = content.Left + (content.Width - width) / 2;
                int y = content.Top + (content.Height - Image.Height) / 2;
                if (TextImageRelation == TextImageRelation.ImageBeforeText || gap == 0)
                {
                    ControlPaint.DrawImageDisabled(e.Graphics, Image, x, y, BackColor);
                    content.X = x + Image.Width + gap;
                    content.Width = Math.Max(0, width - Image.Width - gap);
                }
                else
                    ControlPaint.DrawImageDisabled(e.Graphics, Image, content.Left + (content.Width - Image.Width) / 2, y, BackColor);
            }
            if (content.Width > 0) TextRenderer.DrawText(e.Graphics, Text, Font, content, theme.Hint, flags);
        }
    }

    internal sealed partial class ConsoleTheme
    {
        private static void StyleTitleBar(Form form)
        {
            if (Environment.OSVersion.Version.Build < 17763) return;
            form.HandleCreated -= ApplyTitleBar;
            form.HandleCreated += ApplyTitleBar;
            if (form.IsHandleCreated) ApplyTitleBar(form, EventArgs.Empty);
        }

        private static void ApplyTitleBar(object sender, EventArgs e)
        {
            var form = (Form)sender;
            int dark = ThemeFor(form).IsDark ? 1 : 0;
            if (DwmSetWindowAttribute(form.Handle, 20, ref dark, sizeof(int)) != 0)
                DwmSetWindowAttribute(form.Handle, 19, ref dark, sizeof(int));
        }

        [DllImport("dwmapi.dll")]
        private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attribute, ref int value, int size);

        internal void StyleTabs(TabControl tabs)
        {
            StyleFor(tabs).Theme = this;
            tabs.Font = UiFont;
            tabs.BackColor = Face;
            tabs.ForeColor = Ink;
            tabs.Appearance = TabAppearance.Normal;
            tabs.DrawMode = TabDrawMode.OwnerDrawFixed;
            foreach (TabPage page in tabs.TabPages)
            {
                page.UseVisualStyleBackColor = false;
                page.BackColor = Paper;
                page.ForeColor = Ink;
            }
            tabs.DrawItem -= DrawTab;
            if (!(tabs is ConsoleTabControl)) tabs.DrawItem += DrawTab;
            tabs.SelectedIndexChanged -= InvalidateControl;
            tabs.SelectedIndexChanged += InvalidateControl;
            tabs.Invalidate();
        }

        internal void PaintTabCanvas(TabControl tabs, Graphics graphics, bool focused)
        {
            Fill(graphics, tabs.ClientRectangle, Face);
            var frame = Rectangle.Inflate(tabs.DisplayRectangle, 1, 1);
            if (frame.Width > 1 && frame.Height > 1)
                using (var pen = new Pen(Line))
                    graphics.DrawRectangle(pen, frame.X, frame.Y, frame.Width - 1, frame.Height - 1);
            int selected = tabs.SelectedIndex;
            for (int index = 0; index < tabs.TabCount; index++)
                if (index != selected) PaintTab(tabs, graphics, tabs.GetTabRect(index), index, false, false);
            if (selected >= 0) PaintTab(tabs, graphics, tabs.GetTabRect(selected), selected, true, focused);
        }

        private static void DrawTab(object sender, DrawItemEventArgs e)
        {
            var tabs = (TabControl)sender;
            if (e.Index >= 0 && e.Index < tabs.TabCount)
                ThemeFor(tabs).PaintTab(tabs, e.Graphics, e.Bounds, e.Index,
                    e.Index == tabs.SelectedIndex, (e.State & DrawItemState.Focus) != 0);
        }

        private void PaintTab(TabControl tabs, Graphics graphics, Rectangle bounds, int index, bool selected, bool focused)
        {
            if (bounds.Width <= 1 || bounds.Height <= 1) return;
            var page = tabs.TabPages[index];
            Fill(graphics, bounds, selected ? Paper : Soft);
            using (var pen = new Pen(Line))
                graphics.DrawRectangle(pen, bounds.X, bounds.Y, bounds.Width - 1, bounds.Height - 1);
            if (selected)
            {
                int size = Scale(2, tabs.DeviceDpi);
                Rectangle marker;
                switch (tabs.Alignment)
                {
                    case TabAlignment.Bottom: marker = new Rectangle(bounds.X, bounds.Bottom - size, bounds.Width, size); break;
                    case TabAlignment.Left: marker = new Rectangle(bounds.X, bounds.Y, size, bounds.Height); break;
                    case TabAlignment.Right: marker = new Rectangle(bounds.Right - size, bounds.Y, size, bounds.Height); break;
                    default: marker = new Rectangle(bounds.X, bounds.Y, bounds.Width, size); break;
                }
                Fill(graphics, marker, Accent);
            }
            var textBounds = Rectangle.Inflate(bounds, -Scale(5, tabs.DeviceDpi), 0);
            if (textBounds.Width > 0)
                TextRenderer.DrawText(graphics, page.Text, tabs.Font, textBounds,
                    tabs.Enabled && page.Enabled ? Ink : Hint,
                    TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter |
                    TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis | TextFormatFlags.NoPadding);
            if (selected && focused)
            {
                var focus = Rectangle.Inflate(bounds, -Scale(3, tabs.DeviceDpi), -Scale(3, tabs.DeviceDpi));
                if (focus.Width > 0 && focus.Height > 0)
                    ControlPaint.DrawFocusRectangle(graphics, focus, Ink, Paper);
            }
        }

        internal void StyleField(TextBoxBase field)
        {
            var state = StyleFor(field);
            state.Theme = this;
            field.Font = (state.Role & ConsoleControlRole.Mono) != 0 ? MonoFont : UiFont;
            field.BackColor = Paper;
            field.ForeColor = Ink;
            if (field.BorderStyle == BorderStyle.None) return;
            field.BorderStyle = BorderStyle.FixedSingle;
            if (state.FieldBorder == null) state.FieldBorder = new FieldBorder(field);
            state.FieldBorder.PaintBorder();
        }

        // Draw only the EDIT non-client edge so native selection, caret, IME and text rendering stay untouched.
        private sealed class FieldBorder : NativeWindow
        {
            private const int WmPaint = 0x000F;
            private const int WmSetFocus = 0x0007;
            private const int WmKillFocus = 0x0008;
            private const int WmNcPaint = 0x0085;
            private const int WmEnable = 0x000A;
            private readonly TextBoxBase field;

            internal FieldBorder(TextBoxBase field)
            {
                this.field = field;
                field.HandleCreated += HandleCreated;
                field.HandleDestroyed += HandleDestroyed;
                if (field.IsHandleCreated) HandleCreated(field, EventArgs.Empty);
            }

            private void HandleCreated(object sender, EventArgs e) => AssignHandle(field.Handle);

            private void HandleDestroyed(object sender, EventArgs e)
            {
                if (Handle != IntPtr.Zero) ReleaseHandle();
            }

            protected override void WndProc(ref Message m)
            {
                base.WndProc(ref m);
                switch (m.Msg)
                {
                    case WmPaint:
                    case WmNcPaint:
                    case WmSetFocus:
                    case WmKillFocus:
                    case WmEnable:
                        PaintBorder();
                        break;
                }
            }

            internal void PaintBorder()
            {
                var hwnd = Handle;
                if (hwnd == IntPtr.Zero || field.BorderStyle != BorderStyle.FixedSingle || field.Width < 2 || field.Height < 2)
                    return;
                var dc = GetWindowDC(hwnd);
                if (dc == IntPtr.Zero) return;
                try
                {
                    var theme = ThemeFor(field);
                    Color color = !field.Enabled ? theme.Line : field.Focused ? theme.Accent : theme.Edge;
                    using (var graphics = Graphics.FromHdc(dc))
                    using (var pen = new Pen(color))
                        graphics.DrawRectangle(pen, 0, 0, field.Width - 1, field.Height - 1);
                }
                finally { ReleaseDC(hwnd, dc); }
            }
        }

        [DllImport("user32.dll")]
        private static extern IntPtr GetWindowDC(IntPtr hwnd);

        [DllImport("user32.dll")]
        private static extern int ReleaseDC(IntPtr hwnd, IntPtr dc);
    }
}
