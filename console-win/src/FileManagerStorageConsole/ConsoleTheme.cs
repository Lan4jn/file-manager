using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.IO;
using System.Runtime.CompilerServices;
using System.Runtime.InteropServices;
using System.Security;
using System.Windows.Forms;
using Microsoft.Win32;

namespace FileManagerStorageConsole
{
    internal enum ConsoleButtonRole { Plain, Primary, Danger }

    [Flags]
    internal enum ConsoleControlRole
    {
        None = 0, Mono = 1, Muted = 2, Danger = 4, WarningSurface = 8,
        Paper = 16, Soft = 32, Face = 64
    }

    internal sealed partial class ConsoleTheme
    {
        internal const int DialogBodyPadding = 12;
        internal const int DialogFooterHeight = 42;
        private const string PreferenceKey = @"Software\FileManagerStorageConsole\Appearance";
        private const string PreferenceName = "Theme";
        private enum Preference { Light, Dark }

        private sealed class ControlStyle
        {
            internal ConsoleTheme Theme;
            internal ConsoleButtonRole ButtonRole;
            internal ConsoleControlRole Role;
            internal FieldBorder FieldBorder;
            internal bool DialogHooked;
        }

        private static readonly ConditionalWeakTable<Control, ControlStyle> Styles =
            new ConditionalWeakTable<Control, ControlStyle>();

        internal static ConsoleTheme Light { get; } = new ConsoleTheme(false);
        internal static ConsoleTheme Dark { get; } = new ConsoleTheme(true);
        internal static Font UiFont { get; } = CreateUiFont();
        internal static Font MonoFont { get; } = new Font("Consolas", 9f, FontStyle.Regular, GraphicsUnit.Point);

        internal bool IsDark { get; }
        internal Color Face => Shade(0xf3f3f1, 0x181a1f);
        internal Color Paper => Shade(0xffffff, 0x1e2127);
        internal Color Soft => Shade(0xf7f7f5, 0x14161a);
        internal Color Line => Shade(0xd4d4ce, 0x2d323b);
        internal Color SubtleLine => Shade(0xe5e5e0, 0x262a32);
        internal Color Ink => Shade(0x17181a, 0xe6e8ec);
        internal Color Muted => Shade(0x4b4e54, 0xb8bdc6);
        internal Color Hint => Shade(0x63666c, 0x8d939d);
        internal Color Accent => Shade(0x1d4ed8, 0x4d7cff);
        internal Color Selection => Shade(0xdbeafe, 0x1e3a5f);
        internal Color Stripe => Shade(0xd97706, 0xf09a3e);
        internal Color Good => Shade(0x2f7a3a, 0x64bb82);
        internal Color Teal => Shade(0x0f766e, 0x70bfc5);
        internal Color Warn => Shade(0xa15c07, 0xf09a3e);
        internal Color Error => Shade(0xc2321f, 0xff9198);
        internal Color Sync => Shade(0x1d63c9, 0x8cb3ff);
        internal Color WarningBackground => Shade(0xfff1f1, 0x382028);
        internal Color HttpBackground => Shade(0xfff3d6, 0x392a18);
        private Color Hover => Shade(0xedf3fc, 0x29364b);
        private Color Edge => Shade(0xa2a69f, 0x586371);
        private Color AlternateRow => Shade(0xfbfbfa, 0x1a1d22);

        private ConsoleTheme(bool dark) { IsDark = dark; }
        private Color Shade(int light, int dark) => Rgb(IsDark ? dark : light);
        private static Color Rgb(int rgb) => Color.FromArgb(unchecked((int)0xff000000) | rgb);
        internal static int Scale(int value, int dpi) => Math.Max(1, (value * dpi + 48) / 96);

        private static Font CreateUiFont()
        {
            var font = new Font("Microsoft YaHei UI", 9f, FontStyle.Regular, GraphicsUnit.Point);
            if (string.Equals(font.Name, "Microsoft YaHei UI", StringComparison.OrdinalIgnoreCase)) return font;
            font.Dispose();
            return new Font("Segoe UI", 9f, FontStyle.Regular, GraphicsUnit.Point);
        }

        internal static ConsoleTheme Load()
        {
            try
            {
                using (var key = Registry.CurrentUser.OpenSubKey(PreferenceKey))
                {
                    if (key?.GetValue(PreferenceName) is int value && value == (int)Preference.Dark)
                        return Dark;
                }
            }
            catch (Exception ex) when (PreferenceUnavailable(ex)) { }
            return Light;
        }

        internal void Save()
        {
            try
            {
                using (var key = Registry.CurrentUser.CreateSubKey(PreferenceKey))
                    key?.SetValue(PreferenceName, (int)(IsDark ? Preference.Dark : Preference.Light), RegistryValueKind.DWord);
            }
            catch (Exception ex) when (PreferenceUnavailable(ex)) { }
        }

        private static bool PreferenceUnavailable(Exception ex) =>
            ex is SecurityException || ex is UnauthorizedAccessException || ex is IOException;

        private static ControlStyle StyleFor(Control control) => Styles.GetValue(control, _ => new ControlStyle());

        internal static ConsoleTheme ThemeFor(Control control)
        {
            for (var current = control; current != null; current = current.Parent ?? (current as Form)?.Owner)
                if (Styles.TryGetValue(current, out var state) && state.Theme != null) return state.Theme;
            return Light;
        }

        internal static void SetControlRole(Control control, ConsoleControlRole role) => StyleFor(control).Role = role;
        internal static void SetButtonRole(Button button, ConsoleButtonRole role) => StyleFor(button).ButtonRole = role;

        internal static void ApplyDialog(Form dialog)
        {
            var state = StyleFor(dialog);
            SetControlRole(dialog, ConsoleControlRole.Paper);
            (dialog.Owner == null ? ThemeFor(dialog) : ThemeFor(dialog.Owner)).Apply(dialog);
            if (!state.DialogHooked)
            {
                state.DialogHooked = true;
                dialog.Load += DialogLoad;
            }
        }

        private static void DialogLoad(object sender, EventArgs e)
        {
            var dialog = (Form)sender;
            if (dialog.Owner != null) ThemeFor(dialog.Owner).Apply(dialog);
        }

        internal void Apply(Control root)
        {
            StyleFor(root).Theme = this;
            root.SuspendLayout();
            try { ApplyControl(root); }
            finally { root.ResumeLayout(true); }
        }

        private void ApplyControl(Control control)
        {
            var state = StyleFor(control);
            state.Theme = this;
            var role = state.Role;
            control.Font = (role & ConsoleControlRole.Mono) != 0 ? MonoFont : UiFont;
            switch (control)
            {
                case ToolStrip strip: StyleStrip(strip); break;
                case Form form:
                    form.BackColor = Face;
                    form.ForeColor = Ink;
                    StyleTitleBar(form);
                    break;
                case DataGridView grid: StyleGrid(grid); break;
                case TabControl tabs: StyleTabs(tabs); break;
                case Button button: StyleButton(button, state.ButtonRole); break;
                case TextBoxBase field: StyleField(field); break;
                case ComboBox combo:
                    combo.BackColor = Paper;
                    combo.ForeColor = Ink;
                    if (combo.DrawMode == DrawMode.Normal) combo.FlatStyle = FlatStyle.Flat;
                    break;
                case ListBox list:
                    list.BackColor = Paper;
                    list.ForeColor = Ink;
                    break;
                case ListView list:
                    list.BackColor = Paper;
                    list.ForeColor = Ink;
                    break;
                case TreeView tree:
                    tree.BackColor = Paper;
                    tree.ForeColor = Ink;
                    tree.LineColor = Line;
                    break;
                case TabPage page:
                    page.UseVisualStyleBackColor = false;
                    page.BackColor = Paper;
                    page.ForeColor = Ink;
                    break;
                default:
                    if (control is Label || control is CheckBox || control is RadioButton ||
                        control is GroupBox || control is Panel && !(control is SplitterPanel))
                        control.BackColor = Color.Transparent;
                    else control.BackColor = control is SplitterPanel ? Paper : Face;
                    control.ForeColor = Ink;
                    break;
            }

            if ((role & ConsoleControlRole.WarningSurface) != 0) control.BackColor = WarningBackground;
            else if ((role & ConsoleControlRole.Paper) != 0) control.BackColor = Paper;
            else if ((role & ConsoleControlRole.Soft) != 0) control.BackColor = Soft;
            else if ((role & ConsoleControlRole.Face) != 0) control.BackColor = Face;
            if ((role & ConsoleControlRole.Danger) != 0) control.ForeColor = Error;
            else if ((role & ConsoleControlRole.Muted) != 0) control.ForeColor = Muted;

            control.Paint -= PaintWarningEdge;
            if ((role & ConsoleControlRole.WarningSurface) != 0)
            {
                control.Paint += PaintWarningEdge;
                control.Resize -= InvalidateControl;
                control.Resize += InvalidateControl;
            }
            else control.Resize -= InvalidateControl;

            if (control.ContextMenuStrip != null) StyleStrip(control.ContextMenuStrip);
            if (!(control is DataGridView) && !(control is ToolStrip))
                foreach (Control child in control.Controls) ApplyControl(child);
            control.Invalidate();
        }

        private static void PaintWarningEdge(object sender, PaintEventArgs e)
        {
            var control = (Control)sender;
            if (control.Width < 1 || control.Height < 1) return;
            using (var pen = new Pen(ThemeFor(control).Error))
                e.Graphics.DrawRectangle(pen, 0, 0, control.ClientSize.Width - 1, control.ClientSize.Height - 1);
        }

        private static void InvalidateControl(object sender, EventArgs e) => ((Control)sender).Invalidate();

        internal void StyleButton(Button button, ConsoleButtonRole role)
        {
            var state = StyleFor(button);
            state.Theme = this;
            state.ButtonRole = role;
            button.Font = (state.Role & ConsoleControlRole.Mono) != 0 ? MonoFont : UiFont;
            button.FlatStyle = FlatStyle.Flat;
            button.UseVisualStyleBackColor = false;
            button.BackColor = Face;
            button.ForeColor = role == ConsoleButtonRole.Danger ? Error : Ink;
            button.FlatAppearance.BorderSize = 1;
            button.FlatAppearance.BorderColor = role == ConsoleButtonRole.Primary ? Accent :
                role == ConsoleButtonRole.Danger ? Error : Edge;
            button.FlatAppearance.MouseOverBackColor = Hover;
            button.FlatAppearance.MouseDownBackColor = Selection;
        }

        // The caller owns the clone. The HICON returned by GetHicon is released here.
        internal static Icon CreateIcon()
        {
            using (var image = new Bitmap(32, 32))
            using (var graphics = Graphics.FromImage(image))
            using (var bottom = new SolidBrush(Rgb(0x1e40af)))
            using (var middle = new SolidBrush(Rgb(0x2563eb)))
            using (var top = new SolidBrush(Rgb(0x60a5fa)))
            {
                graphics.SmoothingMode = SmoothingMode.AntiAlias;
                graphics.Clear(Color.Transparent);
                PaintLayer(graphics, bottom, 20);
                PaintLayer(graphics, middle, 15);
                PaintLayer(graphics, top, 10);
                IntPtr handle = image.GetHicon();
                try
                {
                    using (var borrowed = Icon.FromHandle(handle)) return (Icon)borrowed.Clone();
                }
                finally { DestroyIcon(handle); }
            }
        }

        private static void PaintLayer(Graphics graphics, Brush brush, int y) => graphics.FillPolygon(brush,
            new[] { new Point(2, y), new Point(16, y - 7), new Point(30, y),
                    new Point(30, y + 3), new Point(16, y + 10), new Point(2, y + 3) });

        [DllImport("user32.dll")]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool DestroyIcon(IntPtr icon);
    }
}
