// Package client implements the Linux console's Agent management protocol.
package client

import (
	"bytes"
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"crypto/tls"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
	"time"
	"unicode"
)

const (
	apiPrefix          = "/agent/api"
	requestTimeout     = 100 * time.Second
	maintenanceTimeout = 315 * time.Second
	maxResponseBytes   = 32 << 20
)

// PinError reports a leaf fingerprint seen in the TLS handshake, never one
// claimed by an HTTP response. A failed handshake cannot send the request.
type PinError struct {
	Code     string
	Expected string
	Actual   string
}

func (e *PinError) Error() string {
	if e.Code == "pin_required" {
		return "Agent TLS 证书尚未固定，请通过可信渠道核对 SHA-256 指纹"
	}
	return "Agent TLS 叶证书指纹与已固定的指纹不符"
}

// APIError preserves a non-2xx Agent status and its JSON error message.
type APIError struct {
	Status  int
	Message string
}

func (e *APIError) Error() string { return fmt.Sprintf("Agent HTTP %d: %s", e.Status, e.Message) }

// Client sends authenticated requests to one immutable Agent origin.
type Client struct {
	origin string
	token  string
	http   *http.Client
}

// NormalizeURL accepts an HTTP(S) origin, optionally with a single trailing slash.
func NormalizeURL(raw string) (string, error) {
	raw = strings.TrimSpace(raw)
	scheme, authority, ok := strings.Cut(raw, "://")
	scheme = strings.ToLower(scheme)
	authority = strings.TrimSuffix(authority, "/")
	invalid := errors.New("Agent 地址必须是绝对 HTTP(S) 源，不允许用户信息、路径、查询或片段")
	if !ok || (scheme != "http" && scheme != "https") || authority == "" ||
		strings.ContainsAny(authority, "/\\@?#%") || strings.IndexFunc(authority, func(r rune) bool { return unicode.IsSpace(r) || unicode.IsControl(r) }) >= 0 {
		return "", invalid
	}
	u, err := url.Parse(scheme + "://" + authority)
	if err != nil || u.Hostname() == "" || strings.HasSuffix(authority, ":") {
		return "", invalid
	}
	host := strings.ToLower(u.Hostname())
	ip, ipErr := netip.ParseAddr(host)
	bracketed := strings.HasPrefix(authority, "[")
	if (ipErr == nil && ip.Is6()) != bracketed || (!bracketed && strings.Count(authority, ":") > 1) ||
		(ipErr != nil && !validHostname(host)) {
		return "", invalid
	}
	if ipErr == nil {
		host = ip.String()
	}

	port := u.Port()
	if port != "" {
		n, err := strconv.Atoi(port)
		if err != nil || n < 1 || n > 65535 {
			return "", invalid
		}
		if (scheme == "http" && n == 80) || (scheme == "https" && n == 443) {
			port = ""
		} else {
			port = strconv.Itoa(n)
		}
	}
	if port != "" {
		host = net.JoinHostPort(host, port)
	} else if bracketed {
		host = "[" + host + "]"
	}
	return scheme + "://" + host, nil
}

func validHostname(host string) bool {
	host = strings.TrimSuffix(host, ".")
	if len(host) > 253 {
		return false
	}
	for label := range strings.SplitSeq(host, ".") {
		if len(label) == 0 || len(label) > 63 || label[0] == '-' || label[len(label)-1] == '-' {
			return false
		}
		for _, ch := range label {
			if !(ch >= 'a' && ch <= 'z' || ch >= '0' && ch <= '9' || ch == '-') {
				return false
			}
		}
	}
	return true
}

// NormalizePin returns a lowercase SHA-256 hex fingerprint without separators.
// Only a genuinely empty value means that no pin has been configured.
func NormalizePin(raw string) (string, error) {
	if raw == "" {
		return "", nil
	}
	pin := strings.TrimSpace(raw)
	if len(pin) == 3*sha256.Size-1 && (pin[2] == ':' || pin[2] == '-') {
		sep := pin[2]
		var buf strings.Builder
		for i := range sha256.Size {
			from := 3 * i
			if i > 0 && pin[from-1] != sep {
				break
			}
			buf.WriteString(pin[from : from+2])
		}
		pin = buf.String()
	}
	if len(pin) == 2*sha256.Size {
		if _, err := hex.DecodeString(pin); err == nil {
			return strings.ToLower(pin), nil
		}
	}
	return "", errors.New("无效的 Agent TLS 指纹：需要 32 字节 SHA-256 十六进制值")
}

// FormatPin renders a pin as uppercase colon-separated octets for storage
// and display. The empty pin remains empty.
func FormatPin(raw string) (string, error) {
	pin, err := NormalizePin(raw)
	if err != nil || pin == "" {
		return pin, err
	}
	pin = strings.ToUpper(pin)
	var result strings.Builder
	result.Grow(3*sha256.Size - 1)
	for i := 0; i < len(pin); i += 2 {
		if i != 0 {
			result.WriteByte(':')
		}
		result.WriteString(pin[i : i+2])
	}
	return result.String(), nil
}

// New prepares a client without opening a connection. An empty HTTPS pin
// permits discovery of the fingerprint via PinError, but never an HTTP request.
func New(baseURL, token, pin string) (*Client, error) {
	origin, err := NormalizeURL(baseURL)
	if err != nil {
		return nil, err
	}
	if token == "" || strings.IndexFunc(token, func(r rune) bool { return r < '!' || r > '~' }) >= 0 {
		return nil, errors.New("请输入有效的 Agent Bearer Token")
	}
	expected, err := NormalizePin(pin)
	if err != nil {
		return nil, err
	}
	cleartext := strings.HasPrefix(origin, "http://")
	if cleartext && expected != "" {
		return nil, errors.New("已配置 TLS 证书指纹，不能通过明文 HTTP 连接 Agent")
	}
	dialer := &net.Dialer{Timeout: 10 * time.Second, KeepAlive: 30 * time.Second}
	transport := &http.Transport{
		DialContext:         dialer.DialContext,
		TLSHandshakeTimeout: 10 * time.Second,
		IdleConnTimeout:     90 * time.Second,
		MaxIdleConnsPerHost: 4,
	}
	if cleartext {
		transport.DialContext = func(ctx context.Context, network, addr string) (net.Conn, error) {
			host, port, err := net.SplitHostPort(addr)
			if err != nil {
				return nil, err
			}
			if strings.TrimSuffix(host, ".") != "localhost" {
				return dialer.DialContext(ctx, network, addr)
			}
			// Keep localhost on loopback even if DNS or the hosts file is customized.
			if conn, err := dialer.DialContext(ctx, network, net.JoinHostPort("127.0.0.1", port)); err == nil {
				return conn, nil
			}
			return dialer.DialContext(ctx, network, net.JoinHostPort("::1", port))
		}
	} else {
		transport.TLSClientConfig = &tls.Config{
			MinVersion: tls.VersionTLS12,
			// The pinned leaf (including self-signed Agent certificates) is the
			// trust anchor. VerifyConnection rejects absent and changed pins.
			InsecureSkipVerify: true,
			VerifyConnection: func(cs tls.ConnectionState) error {
				if len(cs.PeerCertificates) == 0 {
					return errors.New("Agent TLS 没有提供叶证书")
				}
				leaf := cs.PeerCertificates[0]
				sum := sha256.Sum256(leaf.Raw)
				actual := hex.EncodeToString(sum[:])
				if expected == "" {
					return &PinError{Code: "pin_required", Actual: actual}
				}
				if subtle.ConstantTimeCompare([]byte(expected), []byte(actual)) != 1 {
					return &PinError{Code: "pin_mismatch", Expected: expected, Actual: actual}
				}
				now := time.Now()
				if now.Before(leaf.NotBefore) || now.After(leaf.NotAfter) {
					return errors.New("Agent TLS 叶证书尚未生效或已过期")
				}
				return nil
			},
		}
	}
	return &Client{origin: origin, token: token, http: &http.Client{
		Transport:     transport,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}}, nil
}

// Close releases the client's idle HTTP connections; use a context to cancel
// a request that is in progress.
func (c *Client) Close() { c.http.CloseIdleConnections() }

func (c *Client) send(ctx context.Context, op operation, route string, body json.RawMessage) (json.RawMessage, error) {
	timeout := requestTimeout
	if op.maintenance {
		timeout = maintenanceTimeout
	}
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, op.method, c.origin+apiPrefix+route, bytes.NewReader(body))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Authorization", "Bearer "+c.token)
	req.Header.Set("Accept", "application/json")
	req.Header.Set("Cache-Control", "no-store")
	if len(body) != 0 {
		req.Header.Set("Content-Type", "application/json")
	}
	resp, err := c.http.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	value, err := io.ReadAll(io.LimitReader(resp.Body, maxResponseBytes+1))
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		var problem struct {
			Error string `json:"error"`
		}
		message := http.StatusText(resp.StatusCode)
		if json.Unmarshal(value, &problem) == nil && strings.TrimSpace(problem.Error) != "" {
			message = problem.Error
		}
		if message == "" {
			message = "请求未成功"
		}
		return nil, &APIError{Status: resp.StatusCode, Message: message}
	}
	if err != nil {
		return nil, fmt.Errorf("读取 Agent 响应: %w", err)
	}
	if len(value) > maxResponseBytes {
		return nil, errors.New("Agent 响应过大")
	}
	if !json.Valid(value) || bytes.Equal(bytes.TrimSpace(value), []byte("null")) {
		return nil, errors.New("Agent 返回了无效的 JSON")
	}
	if op.confirmation != "" {
		var confirmation map[string]json.RawMessage
		if json.Unmarshal(value, &confirmation) != nil || !bytes.Equal(confirmation[op.confirmation], []byte("true")) {
			return nil, errors.New("Agent 未确认删除请求已成功执行")
		}
	}
	return json.RawMessage(value), nil
}
