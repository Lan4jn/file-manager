package installer

import (
	"encoding/json"
	"errors"
	"strings"
)

const resultPrefix = "FM_AGENT_INSTALL_RESULT="

// Result follows install-agent.sh's machine-readable protocol. AdminToken and
// DataToken are plaintext credentials; never send the struct to a log/UI.
type Result struct {
	OK          bool   `json:"ok"`
	Action      string `json:"action"`
	Mode        string `json:"mode"`
	Endpoint    string `json:"endpoint"`
	AdminToken  string `json:"adminToken"`
	DataToken   string `json:"dataToken"`
	TLSEnabled  bool   `json:"tlsEnabled"`
	CertSHA256  string `json:"certSha256"`
	Version     string `json:"version"`
	InstallDir  string `json:"installDir"`
	RootDir     string `json:"rootDir"`
	ServiceName string `json:"serviceName"`
}

func parseResult(stdout, mode string) (Result, error) {
	var r Result
	seen := false
	for line := range strings.SplitSeq(stdout, "\n") {
		payload, ok := strings.CutPrefix(strings.TrimSuffix(line, "\r"), resultPrefix)
		if !ok {
			continue
		}
		if seen || json.Unmarshal([]byte(payload), &r) != nil {
			return Result{}, errors.New("安装脚本返回了重复或无效的结构化结果")
		}
		seen = true
	}
	if !seen || !r.OK || r.Mode != mode || r.Action != "install" || !validToken(r.AdminToken) ||
		(r.Mode == ModeData && (!validToken(r.DataToken) || r.AdminToken == r.DataToken)) ||
		(r.Mode == ModeControl && r.DataToken != "") {
		return Result{}, errors.New("安装脚本缺少有效的成功结果或凭据")
	}
	if _, _, err := registrationEndpoint(r); err != nil {
		return Result{}, err
	}
	for _, s := range []string{r.Endpoint, r.CertSHA256, r.Version, r.InstallDir, r.RootDir, r.ServiceName} {
		if !printable(s) || containsCredential(s, r.AdminToken, r.DataToken) {
			return Result{}, errors.New("安装结果包含不安全的显示字符")
		}
	}
	return r, nil
}

func validToken(token string) bool {
	return len(token) >= 32 && len(token) <= 4096 && !strings.ContainsFunc(token, func(r rune) bool { return r < '!' || r > '~' })
}
