using System;
using System.Globalization;
using System.Windows.Forms;

namespace FileManagerStorageConsole
{
    internal static class CertificateUi
    {
        internal static CertificatePinValidator Create(Control owner, HostProfile profile, Func<bool> canConfirm = null)
        {
            return new CertificatePinValidator(profile.TrustedCertSha256, prompt =>
            {
                bool Confirm()
                {
                    bool CanConfirm() => !owner.IsDisposed && !owner.Disposing && (canConfirm == null || canConfirm());

                    if (!CanConfirm()) return false;
                    string LocalDate(DateTime value) => value.ToString("yyyy-MM-dd HH:mm:ss zzz", CultureInfo.InvariantCulture);
                    string subject = prompt.Subject?.Replace('\r', ' ').Replace('\n', ' ');
                    string details = $"主机：{profile.Name} ({profile.BaseUrl})\n主题：{subject}\n" +
                        $"有效期：{LocalDate(prompt.NotBefore)} 至 {LocalDate(prompt.NotAfter)}\n\n" +
                        $"SHA-256 指纹：\n{prompt.Fingerprint}";

                    if (prompt.IsChanged)
                    {
                        MessageBox.Show(owner, "证书指纹与该档案的信任记录不符，已拒绝连接。\n" +
                            "请通过独立渠道核对；确认是合法换证后，再在主机档案中重置指纹。\n\n" +
                            details + "\n原指纹：\n" + prompt.PreviousFingerprint,
                            "证书指纹已变更", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                        return false;
                    }

                    var result = MessageBox.Show(owner, "系统没有验证此证书。请与 Agent 管理员核对以下指纹，" +
                        "仅在核对一致后选择“是”。\n\n" + details + "\n\n是否信任此证书？",
                        "首次信任 Agent 证书", MessageBoxButtons.YesNo, MessageBoxIcon.Warning, MessageBoxDefaultButton.Button2);
                    return result == DialogResult.Yes && CanConfirm();
                }

                try
                {
                    if (owner.IsDisposed || !owner.IsHandleCreated) return false;
                    return owner.InvokeRequired ? (bool)owner.Invoke((Func<bool>)Confirm) : Confirm();
                }
                catch (InvalidOperationException)
                {
                    // 窗口可能在网络线程排队确认期间已关闭；宁可拒绝证书。
                    return false;
                }
            });
        }
    }
}
