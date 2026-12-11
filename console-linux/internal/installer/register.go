package installer

import (
	"context"
	"encoding/json"
	"errors"
	"regexp"
	"strings"

	"file-manager/console-linux/internal/client"
	"file-manager/console-linux/internal/profile"
)

// RegistrationOptions selects the existing profile store and a name for the
// new record. Data mode uses Target, if set, instead of re-reading Profile.
// A caller may snapshot its currently connected host before installing.
type RegistrationOptions struct {
	Config, Profile, ProfileName, DatasourceName string
	Target                                       *profile.Profile
	ExpectedControl                              *ProfileExpectation
}

// ProfileExpectation guards a control registration against intervening
// updates. A nil Profile requires that the name be unused. Omit the guard in
// RegistrationOptions to allow an unconditional explicitly named save.
type ProfileExpectation struct {
	Profile *profile.Profile
}

// RegistrationResult contains no credentials. If the connectivity test
// fails after creation, DatasourceID still identifies the created resource.
type RegistrationResult struct {
	ProfileName  string `json:"profileName,omitempty"`
	DatasourceID string `json:"datasourceId,omitempty"`
}

// Register saves a control profile, or uses the selected main control
// profile to create and test a REMOTE_AGENT datasource for a data Agent.
func Register(ctx context.Context, r Result, o RegistrationOptions) (RegistrationResult, error) {
	if err := ctx.Err(); err != nil {
		return RegistrationResult{}, err
	}
	endpoint, pin, err := registrationEndpoint(r)
	if err != nil {
		return RegistrationResult{}, err
	}
	store := profile.Store{Path: o.Config}
	switch r.Mode {
	case ModeControl:
		if strings.TrimSpace(o.ProfileName) == "" || !printable(o.ProfileName) {
			return RegistrationResult{}, errors.New("control 回填需要有效的档案名称")
		}
		if !validToken(r.AdminToken) {
			return RegistrationResult{}, errors.New("安装结果没有有效的 Admin Token")
		}
		next := profile.Profile{Name: o.ProfileName, URL: endpoint, Token: r.AdminToken, Pin: pin}
		var saveErr error
		if o.ExpectedControl != nil {
			saveErr = store.SaveInstalledFor(next, o.ExpectedControl.Profile)
		} else {
			saveErr = store.SaveInstalled(next)
		}
		if errors.Is(saveErr, profile.ErrProfileChanged) {
			return RegistrationResult{}, profile.ErrProfileChanged
		}
		if saveErr != nil {
			return RegistrationResult{}, errors.New("无法安全保存控制档案；请检查档案路径和权限")
		}
		return RegistrationResult{ProfileName: o.ProfileName}, nil
	case ModeData:
		if strings.TrimSpace(o.DatasourceName) == "" || !printable(o.DatasourceName) {
			return RegistrationResult{}, errors.New("data 回填需要有效的数据源名称")
		}
		if !validToken(r.DataToken) || strings.HasPrefix(r.DataToken, "env:") || strings.HasPrefix(r.DataToken, "file:") || strings.HasPrefix(r.DataToken, "enc:") {
			return RegistrationResult{}, errors.New("安装结果没有可用于注册的 Data Token")
		}
		var target profile.Profile
		if o.Target != nil {
			target = *o.Target
		} else {
			target, err = store.Get(o.Profile)
			if err != nil {
				return RegistrationResult{}, errors.New("无法读取所选主控制档案")
			}
		}
		return registerData(ctx, target, strings.TrimSpace(o.DatasourceName), endpoint, pin, r)
	default:
		return RegistrationResult{}, errors.New("回填只支持 data 或 control 模式")
	}
}

func registrationEndpoint(r Result) (endpoint, pin string, err error) {
	endpoint, err = client.NormalizeURL(r.Endpoint)
	if err != nil || !printable(r.Endpoint) || strings.TrimSpace(r.Endpoint) != r.Endpoint {
		return "", "", errors.New("安装结果没有有效的 HTTP(S) Agent 地址")
	}
	pin, err = client.FormatPin(r.CertSHA256)
	if err != nil || (pin != "") != r.TLSEnabled || strings.HasPrefix(endpoint, "https://") != r.TLSEnabled {
		return "", "", errors.New("安装结果的 TLS 状态或证书指纹无效")
	}
	return endpoint, pin, nil
}

var receiptID = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$`)

func registerData(ctx context.Context, p profile.Profile, name, endpoint, pin string, r Result) (RegistrationResult, error) {
	c, err := client.New(p.URL, p.Token, p.Pin)
	if err != nil {
		return RegistrationResult{}, errors.New("所选主控制档案的连接配置无效")
	}
	defer c.Close()
	body, _ := json.Marshal(map[string]any{
		"name": name, "type": "REMOTE_AGENT", "enabled": true, "readOnly": false, "defaultSource": false,
		"config": map[string]string{"endpoint": endpoint, "dataToken": r.DataToken, "certSha256": pin},
	})
	raw, err := c.CreateDatasource(ctx, body)
	if err != nil {
		return RegistrationResult{}, phaseError(ctx, "主控制节点未确认创建远程数据源；请先检查数据源列表，避免重复创建")
	}
	var created struct {
		ID string `json:"id"`
	}
	if json.Unmarshal(raw, &created) != nil || !receiptID.MatchString(created.ID) || containsCredential(created.ID, p.Token, r.AdminToken, r.DataToken) {
		return RegistrationResult{}, errors.New("主控制节点未返回安全有效的数据源 ID；请先检查数据源列表")
	}
	outcome := RegistrationResult{DatasourceID: created.ID}
	probe, _ := json.Marshal(map[string]string{"id": created.ID})
	raw, err = c.TestDatasource(ctx, probe)
	if err != nil {
		return outcome, phaseError(ctx, "已创建远程数据源，但无法完成连通性测试；请检查 Agent 地址和网络后重测")
	}
	var status struct {
		Healthy bool `json:"healthy"`
	}
	if json.Unmarshal(raw, &status) != nil || !status.Healthy {
		return outcome, errors.New("已创建远程数据源，但连通性测试未通过；请检查 Agent 地址和网络后重测")
	}
	return outcome, nil
}

func containsCredential(s string, secrets ...string) bool {
	for _, token := range secrets {
		if token != "" && (s == token || len(token) >= 8 && strings.Contains(s, token)) {
			return true
		}
	}
	return false
}
