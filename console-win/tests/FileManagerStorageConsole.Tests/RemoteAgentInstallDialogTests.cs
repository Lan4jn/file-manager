using System;
using System.Collections.Generic;
using System.Drawing;
using System.Linq;
using System.Windows.Forms;

namespace FileManagerStorageConsole.Tests
{
    internal static class RemoteAgentInstallDialogTests
    {
        internal static void Run(Action<string, Action> test)
        {
            test("远程安装弹窗从模态所有者继承浅色主题", () => ModalTheme(ConsoleTheme.Light));
            test("远程安装弹窗从模态所有者继承深色主题", () => ModalTheme(ConsoleTheme.Dark));
            test("远程安装弹窗无在线主节点时禁用 data 回填而不影响 control", RegistrationAvailability);
        }

        private static void ModalTheme(ConsoleTheme theme)
        {
            using (var owner = new Form { ClientSize = new Size(320, 200), ShowInTaskbar = false })
            using (var dialog = new RemoteAgentInstallDialog())
            {
                theme.Apply(owner);
                owner.Show();

                Exception failure = null;
                var shown = false;
                dialog.Shown += (_, __) =>
                {
                    try
                    {
                        shown = true;
                        Check(dialog.Modal && dialog.Owner == owner && dialog.Visible, "应作为所有者的真实模态弹窗显示");
                        CheckControlsFit(dialog);
                        Check(dialog.BackColor == theme.Paper && dialog.ForeColor == theme.Ink, "背景和前景应取自所有者的对话框色板");
                        var ssh = Find<TextBox>(dialog, "sshTarget");
                        Check(ssh.Visible && ssh.BackColor == theme.Paper && ssh.ForeColor == theme.Ink, "SSH 输入框应可见并遵循主题");
                        var log = Find<TextBox>(dialog, "installLog");
                        Check(log.Visible && log.Multiline && log.ReadOnly && log.BackColor == theme.Soft && log.ForeColor == theme.Ink,
                            "实时日志必须可见、只读，并应用对应主题");
                        var start = Find<Button>(dialog, "startInstall");
                        Check(start.Visible && start.FlatAppearance.BorderColor == theme.Accent && start.ForeColor == theme.Ink,
                            "安装主按钮应采用统一主题的主按钮样式");
                        dialog.Size = dialog.MinimumSize;
                        CheckControlsFit(dialog);
                    }
                    catch (Exception ex) { failure = ex; }
                    finally { dialog.BeginInvoke(new Action(dialog.Close)); }
                };
                dialog.ShowDialog(owner);
                Check(shown, "未触发真正的模态显示事件");
                if (failure != null) throw failure;
            }
        }

        private static void RegistrationAvailability()
        {
            using (var dialog = new RemoteAgentInstallDialog(false, (result, name, token) =>
                System.Threading.Tasks.Task.FromResult("已回填")))
            {
                var mode = Find<ComboBox>(dialog, "agentMode");
                var autoApply = Find<CheckBox>(dialog, "autoApply");
                var name = Find<TextBox>(dialog, "applyName");
                var bind = Find<TextBox>(dialog, "bindAddress");
                var root = Find<TextBox>(dialog, "rootDirectory");
                Check(mode.Text == "data" && !autoApply.Enabled && !autoApply.Checked && !name.Enabled && root.Enabled,
                    "无在线主节点时 data 只能安装，仍应可编辑数据根目录");
                mode.SelectedItem = "control";
                Check(autoApply.Enabled && bind.Text == "127.0.0.1" && !root.Enabled,
                    "control 可回填主机，默认监听回环且不接受数据根目录");
                autoApply.Checked = true;
                Check(name.Enabled && name.Text.Length == 0, "control 回填名称须由操作员显式输入");
                mode.SelectedItem = "data";
                Check(!autoApply.Checked && !autoApply.Enabled && !name.Enabled && root.Enabled,
                    "切回 data 必须撤销无法执行的回填，但保留根目录编辑");
            }
        }

        private static void CheckControlsFit(Form dialog)
        {
            var clipped = new List<string>();
            foreach (var control in Descendants(dialog).Where(c => c.Visible &&
                (c is TextBox || c is ComboBox || c is Button || c is CheckBox)))
            {
                var bounds = control.Parent.RectangleToScreen(control.Bounds);
                for (var container = control.Parent; container != null; container = container.Parent)
                {
                    if (bounds.Width > 0 && bounds.Height > 0 && container.RectangleToScreen(container.ClientRectangle).Contains(bounds)) continue;
                    clipped.Add(control.AccessibleName ?? control.Text);
                    break;
                }
            }
            Check(clipped.Count == 0, "控件超出可视客户区：" + string.Join("、", clipped));
        }

        private static T Find<T>(Control parent, string name) where T : Control =>
            Descendants(parent).OfType<T>().Single(control => control.Name == name);

        private static IEnumerable<Control> Descendants(Control parent)
        {
            foreach (Control child in parent.Controls)
            {
                yield return child;
                foreach (var nested in Descendants(child)) yield return nested;
            }
        }

        private static void Check(bool condition, string message)
        {
            if (!condition) throw new InvalidOperationException(message);
        }
    }
}
