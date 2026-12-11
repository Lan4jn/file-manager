using System;
using System.Security.Principal;
using System.Threading;
using System.Windows.Forms;

namespace FileManagerStorageConsole
{
    internal static class Program
    {
        [STAThread]
        private static void Main()
        {
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);

            // The roaming profile belongs to the Windows user, not to a particular desktop session.
            using (var identity = WindowsIdentity.GetCurrent())
            using (var instance = new Mutex(false, @"Global\FileManagerStorageConsole-" + identity.User.Value, out bool created))
            {
                if (!created)
                {
                    MessageBox.Show("当前 Windows 用户已打开存储控制台。", "存储控制台",
                        MessageBoxButtons.OK, MessageBoxIcon.Information);
                    return;
                }
                TlsBootstrap.Configure();
                Application.Run(new MainForm());
            }
        }
    }
}
