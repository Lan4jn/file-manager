package gui

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"mime"
	"net/http"
	"strings"
	"time"

	"file-manager/console-linux/internal/client"
	"file-manager/console-linux/internal/profile"
)

const maxRequestBody = 1 << 20

type apiProblem struct {
	Code     string `json:"code"`
	Message  string `json:"message"`
	Status   int    `json:"status,omitempty"`
	Actual   string `json:"actual,omitempty"`
	Expected string `json:"expected,omitempty"`
}

func writeJSON(w http.ResponseWriter, status int, value any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	json.NewEncoder(w).Encode(value)
}

func writeError(w http.ResponseWriter, status int, code, message string) {
	writeJSON(w, status, apiProblem{Code: code, Message: message})
}

func readJSON(w http.ResponseWriter, r *http.Request, dst any) bool {
	mediaType, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if err != nil || mediaType != "application/json" {
		writeError(w, http.StatusUnsupportedMediaType, "unsupported_media_type", "请求需使用 application/json。")
		return false
	}
	if r.ContentLength > maxRequestBody {
		writeError(w, http.StatusRequestEntityTooLarge, "body_too_large", "请求内容过大。")
		return false
	}
	decoder := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxRequestBody))
	decoder.DisallowUnknownFields()
	if err = decoder.Decode(dst); err == nil {
		var trailing json.RawMessage
		err = decoder.Decode(&trailing)
		if errors.Is(err, io.EOF) {
			return true
		}
	}
	var sizeErr *http.MaxBytesError
	if errors.As(err, &sizeErr) {
		writeError(w, http.StatusRequestEntityTooLarge, "body_too_large", "请求内容过大。")
	} else {
		writeError(w, http.StatusBadRequest, "invalid_json", "请求内容必须是一个有效的 JSON 对象，且只包含支持的字段。")
	}
	return false
}

type publicProfile struct {
	Name     string `json:"name"`
	URL      string `json:"url"`
	Pin      string `json:"pin"`
	Revision string `json:"revision"`
}

func (s *console) profileRevision(p profile.Profile) string {
	data, _ := json.Marshal(p) // Profile contains only strings.
	mac := hmac.New(sha256.New, []byte(s.revisionKey))
	mac.Write(data)
	return base64.RawURLEncoding.EncodeToString(mac.Sum(nil))
}

type profileList struct {
	Profiles []publicProfile `json:"profiles"`
	Selected string          `json:"selected"`
	CSRF     string          `json:"csrf"`
}

func (s *console) profiles(w http.ResponseWriter) {
	s.profilesMu.Lock()
	defer s.profilesMu.Unlock()
	s.writeProfiles(w)
}

// The caller must hold profilesMu so a mutation and its refreshed snapshot
// cannot be interleaved by another request.
func (s *console) writeProfiles(w http.ResponseWriter) {
	items, err := s.store.List()
	if err != nil {
		writeProfileError(w, err)
		return
	}
	view := profileList{Profiles: make([]publicProfile, 0, len(items)), CSRF: s.csrf}
	for _, p := range items {
		view.Profiles = append(view.Profiles, publicProfile{Name: p.Name, URL: p.URL, Pin: p.Pin, Revision: s.profileRevision(p)})
		if p.Name == s.selected {
			view.Selected = p.Name
		}
	}
	if view.Selected == "" && len(view.Profiles) > 0 {
		view.Selected = view.Profiles[0].Name
	}
	writeJSON(w, http.StatusOK, view)
}

func (s *console) changeProfile(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Action   string `json:"action"`
		Name     string `json:"name"`
		Revision string `json:"revision"`
		URL      string `json:"url"`
		Token    string `json:"token"`
		Pin      string `json:"pin"`
	}
	if !readJSON(w, r, &req) {
		return
	}
	if strings.TrimSpace(req.Name) == "" {
		writeError(w, http.StatusBadRequest, "invalid_profile", "必须指定主机档案名称。")
		return
	}
	s.profilesMu.Lock()
	defer s.profilesMu.Unlock()
	var err error
	switch req.Action {
	case "add":
		if req.Pin != "" {
			writeError(w, http.StatusBadRequest, "invalid_profile", "请先添加主机档案，再验证证书指纹。")
			return
		}
		err = s.store.Add(profile.Profile{Name: req.Name, URL: req.URL, Token: req.Token})
	case "edit", "remove", "reset-pin", "trust-pin":
		p, getErr := s.profileForRevision(req.Name, req.Revision)
		if getErr != nil {
			writeProfileError(w, getErr)
			return
		}
		switch req.Action {
		case "edit":
			if req.Pin != "" {
				writeError(w, http.StatusBadRequest, "invalid_profile", "编辑主机时不能提交证书指纹，请另行验证。")
				return
			}
			err = s.store.EditFor(p, req.URL, req.Token)
		case "remove":
			err = s.store.RemoveFor(p)
		case "reset-pin":
			err = s.store.SetPinFor(p, "")
		case "trust-pin":
			pin, pinErr := client.NormalizePin(req.Pin)
			if pinErr != nil || pin == "" {
				writeError(w, http.StatusBadRequest, "invalid_pin", "请输入有效的 SHA-256 证书指纹。")
				return
			}
			if !strings.HasPrefix(p.URL, "https://") {
				writeError(w, http.StatusBadRequest, "tls_required", "仅 HTTPS 地址可以验证证书指纹。")
				return
			}
			if err = verifyPin(r.Context(), p.URL, pin); err != nil {
				writeAgentError(w, err, "")
				return
			}
			err = s.store.SetPinFor(p, pin)
		}
	default:
		writeError(w, http.StatusBadRequest, "invalid_action", "未知的主机档案操作。")
		return
	}
	if err != nil {
		writeProfileError(w, err)
		return
	}
	s.writeProfiles(w)
}

// Only observe the leaf presented by an actual TLS handshake. The client
// stops before sending HTTP when unpinned; a non-secret token adds defense in depth.
func verifyPin(ctx context.Context, addr, expected string) error {
	ctx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()
	c, err := client.New(addr, "fmctl-pin-probe", "")
	if err != nil {
		return err
	}
	defer c.Close()
	_, err = c.Call(ctx, "ping", client.Params{})
	var pinErr *client.PinError
	if !errors.As(err, &pinErr) || pinErr.Code != "pin_required" {
		return errors.New("certificate probe did not return an untrusted peer fingerprint")
	}
	actual, err := client.NormalizePin(pinErr.Actual)
	if err != nil || actual == "" {
		return errors.New("certificate probe returned an invalid fingerprint")
	}
	if !secureEqual(actual, expected) {
		return &client.PinError{Code: "pin_mismatch", Expected: expected, Actual: actual}
	}
	return nil
}

func writeProfileError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, profile.ErrNoProfiles), errors.Is(err, profile.ErrNotFound):
		writeError(w, http.StatusNotFound, "profile_not_found", "未找到主机档案。")
	case errors.Is(err, profile.ErrDuplicate):
		writeError(w, http.StatusConflict, "profile_exists", "已存在同名主机档案。")
	case errors.Is(err, profile.ErrProfileChanged):
		writeError(w, http.StatusConflict, "profile_changed", "验证期间主机档案发生变化，请刷新后重新验证。")
	case errors.Is(err, profile.ErrPinAlreadySet):
		writeError(w, http.StatusConflict, "pin_already_set", "请先重置已保存的指纹，然后再信任新指纹。")
	case errors.Is(err, profile.ErrInvalidProfile):
		writeError(w, http.StatusBadRequest, "invalid_profile", "主机档案信息无效，请检查名称、HTTP(S) 地址和令牌；改变地址时必须重新填写令牌。")
	default:
		writeError(w, http.StatusInternalServerError, "profile_store", "无法读取或更新主机档案。")
	}
}

// profileForRevision must be called with profilesMu held. The returned value
// is the exact snapshot acknowledged by the UI, even if the store changes later.
func (s *console) profileForRevision(name, revision string) (profile.Profile, error) {
	if revision == "" {
		return profile.Profile{}, profile.ErrProfileChanged
	}
	var p profile.Profile
	var err error
	if name == "" && s.selected != "" {
		p, err = s.store.Get(s.selected)
		if errors.Is(err, profile.ErrNoProfiles) || errors.Is(err, profile.ErrNotFound) {
			p, err = s.store.Get("")
		}
	} else {
		p, err = s.store.Get(name)
	}
	if errors.Is(err, profile.ErrNoProfiles) || errors.Is(err, profile.ErrNotFound) ||
		(err == nil && !secureEqual(revision, s.profileRevision(p))) {
		return profile.Profile{}, profile.ErrProfileChanged
	}
	return p, err
}

func (s *console) call(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Profile  string        `json:"profile"`
		Revision string        `json:"revision"`
		Op       string        `json:"op"`
		Params   client.Params `json:"params"`
	}
	if !readJSON(w, r, &req) {
		return
	}
	s.profilesMu.Lock()
	p, err := s.profileForRevision(req.Profile, req.Revision)
	s.profilesMu.Unlock()
	if err != nil {
		writeProfileError(w, err)
		return
	}
	c, err := client.New(p.URL, p.Token, p.Pin)
	if err != nil {
		writeAgentError(w, err, p.Token)
		return
	}
	defer c.Close()
	// The client maps named operations onto a fixed table of Agent routes;
	// the browser never supplies a request URL, HTTP method, or headers.
	body, err := c.Call(r.Context(), req.Op, req.Params)
	if err != nil {
		writeAgentError(w, err, p.Token)
		return
	}
	if containsSecret(body, p.Token) {
		writeError(w, http.StatusBadGateway, "unsafe_agent_response", "Agent 响应包含敏感信息，已阻止显示。")
		return
	}
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Write(body)
}

// Inspect decoded JSON strings (including keys), so escaping cannot hide a
// credential. Accepted responses are forwarded verbatim, not re-encoded.
func containsSecret(body json.RawMessage, secret string) bool {
	if secret == "" {
		return false
	}
	decoder := json.NewDecoder(bytes.NewReader(body))
	decoder.UseNumber()
	for {
		token, err := decoder.Token()
		if errors.Is(err, io.EOF) {
			return false
		}
		if err != nil {
			return true
		}
		if value, ok := token.(string); ok && strings.Contains(value, secret) {
			return true
		}
	}
}

func writeAgentError(w http.ResponseWriter, err error, secret string) {
	var pinErr *client.PinError
	var apiErr *client.APIError
	switch {
	case errors.As(err, &pinErr):
		message := "远端证书指纹与已确认的指纹不符。"
		if pinErr.Code == "pin_required" {
			message = "尚未信任此主机的证书指纹。"
		}
		writeJSON(w, http.StatusConflict, apiProblem{Code: pinErr.Code, Message: message, Actual: pinErr.Actual, Expected: pinErr.Expected})
	case errors.As(err, &apiErr):
		status := apiErr.Status
		if status < 400 || status > 599 {
			status = http.StatusBadGateway
		}
		message := apiErr.Message
		if message == "" || (secret != "" && strings.Contains(message, secret)) {
			message = "Agent 拒绝了请求。"
		}
		writeJSON(w, status, apiProblem{Code: "agent_error", Message: message, Status: apiErr.Status})
	case errors.Is(err, client.ErrInvalidRequest):
		message := err.Error()
		if secret != "" && strings.Contains(message, secret) {
			message = "Agent 操作或参数无效。"
		}
		writeError(w, http.StatusBadRequest, "invalid_operation", message)
	default:
		writeError(w, http.StatusBadGateway, "agent_unavailable", "无法连接 Agent 或验证其响应。")
	}
}
