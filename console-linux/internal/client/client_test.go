package client_test

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"file-manager/console-linux/internal/client"
)

func TestAgentRoutes(t *testing.T) {
	payload := json.RawMessage(`{"sample":true}`)
	const prefix = "/agent/api"
	for _, tc := range []struct {
		op, method, target string
		p                  client.Params
		body, response     string
	}{
		{"ping", "GET", "/ping", client.Params{}, "", ""},
		{"info", "GET", "/info", client.Params{}, "", ""},
		{"health", "GET", "/health", client.Params{}, "", ""},
		{"datasource.list", "GET", "/datasources", client.Params{}, "", ""},
		{"datasource.get", "GET", "/datasources/a%20%23%25%3F%E4%B8%AD", client.Params{ID: "a #%?中"}, "", ""},
		{"datasource.create", "POST", "/datasources", client.Params{Body: payload}, string(payload), ""},
		{"datasource.update", "PUT", "/datasources/d1", client.Params{DatasourceID: "d1", Body: payload}, string(payload), ""},
		{"datasource.delete", "DELETE", "/datasources/d1", client.Params{ID: "d1"}, "", `{"ok":true}`},
		{"datasource.test", "POST", "/datasources/test", client.Params{Body: payload}, string(payload), ""},
		{"datasource.scan", "GET", "/datasources/d1/scan-zones", client.Params{DatasourceID: "d1"}, "", ""},
		{"datasource.toggle", "POST", "/datasources/d1/toggle", client.Params{ID: "d1", Body: json.RawMessage(`{"enabled":false}`)}, `{"enabled":false}`, ""},
		{"datasource.default", "POST", "/datasources/d1/default", client.Params{ID: "d1"}, "", ""},
		{"zone.list", "GET", "/zones", client.Params{}, "", ""},
		{"zone.create", "POST", "/zones", client.Params{Body: json.RawMessage(`{"name":"目录","datasourceId":"d1","readOnly":false}`)}, `{"name":"目录","datasourceId":"d1","readOnly":false}`, ""},
		{"zone.update", "PUT", "/zones/z1", client.Params{ZoneID: "z1", Body: json.RawMessage(`{"name":"新名称","description":"","readOnly":false}`)}, `{"name":"新名称","description":"","readOnly":false}`, ""},
		{"zone.delete", "DELETE", "/zones/z1?keepPhysicalData=true", client.Params{ZoneID: "z1"}, "", `{"ok":true}`},
		{"zone.delete", "DELETE", "/zones/z1?keepPhysicalData=false", client.Params{ID: "z1", DeleteData: true}, "", `{"ok":true}`},
		{"zone.import", "POST", "/datasources/d1/import-zones", client.Params{DatasourceID: "d1", Body: payload}, string(payload), ""},
		{"fs.browse", "GET", "/fs/browse", client.Params{}, "", ""},
		{"fs.browse", "GET", "/fs/browse?path=%2Fdata%2Fa%2Bb+%26%3D%23%E4%B8%AD", client.Params{Path: "/data/a+b &=#中"}, "", ""},
		{"replica.list", "GET", "/zones/z1/replicas", client.Params{ZoneID: "z1"}, "", ""},
		{"replica.bind", "POST", "/zones/z1/replicas", client.Params{ZoneID: "z1", Body: payload}, string(payload), ""},
		{"replica.update", "PUT", "/zones/z1/replicas/r1", client.Params{ZoneID: "z1", ReplicaID: "r1", Body: payload}, string(payload), ""},
		{"replica.unbind", "DELETE", "/zones/z1/replicas/r1", client.Params{ZoneID: "z1", ReplicaID: "r1"}, "", `{"deleted":true}`},
		{"replica.tasks", "GET", "/zones/z1/replication-tasks?page=2&size=15&status=DEAD", client.Params{ZoneID: "z1", Status: "DEAD", Page: 2, Size: 15}, "", ""},
		{"replica.tasks", "GET", "/zones/z1/replication-tasks?page=0&size=20", client.Params{ZoneID: "z1"}, "", ""},
		{"replica.retry-dead", "POST", "/zones/z1/replication-tasks/retry-dead", client.Params{ZoneID: "z1"}, "", ""},
		{"replica.reconcile", "POST", "/zones/z1/reconcile", client.Params{ZoneID: "z1"}, "", ""},
		{"replica.recover", "POST", "/zones/z1/recover?expectedDatasourceId=d1&expectedPhysicalName=a%2Bb+%26%E4%B8%AD", client.Params{ZoneID: "z1", ReplicaID: "r1", ExpectedDatasourceID: "d1", ExpectedPhysicalName: "a+b &中", Body: json.RawMessage(`{"replicaId":"r1","verifySha256":false}`)}, `{"replicaId":"r1","verifySha256":false}`, ""},
		{"replica.recover", "POST", "/zones/z1/recover", client.Params{ZoneID: "z1", ReplicaID: "r1"}, `{"replicaId":"r1","verifySha256":true}`, ""},
		{"replica.overview", "GET", "/replication/overview", client.Params{}, "", ""},
	} {
		t.Run(tc.op, func(t *testing.T) {
			result := tc.response
			if result == "" {
				result = `{"response":[1,"二"]}`
			}
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.Method != tc.method || r.RequestURI != prefix+tc.target {
					t.Errorf("request = %s %s, want %s %s", r.Method, r.RequestURI, tc.method, prefix+tc.target)
				}
				if r.Header.Get("Authorization") != "Bearer admin-token" || r.Header.Get("X-Agent-Token") != "" {
					t.Error("wrong authentication headers")
				}
				if r.Header.Get("Accept") != "application/json" || r.Header.Get("Cache-Control") != "no-store" {
					t.Error("missing JSON or no-store request headers")
				}
				body, err := io.ReadAll(r.Body)
				if err != nil || string(body) != tc.body {
					t.Errorf("request body = %s (%v), want %s", body, err, tc.body)
				}
				if tc.body != "" && r.Header.Get("Content-Type") != "application/json" {
					t.Error("missing JSON content type")
				}
				fmt.Fprint(w, result)
			}))
			defer srv.Close()
			c := makeClient(t, srv.URL, "")
			raw, err := c.Call(context.Background(), tc.op, tc.p)
			if err != nil || string(raw) != result {
				t.Fatalf("response = %s (%v), want %s", raw, err, result)
			}
		})
	}
}

func TestTLSPinStopsUntrustedRequestsBeforeHTTP(t *testing.T) {
	var requests atomic.Int32
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		if r.Header.Get("Authorization") != "Bearer admin-token" {
			t.Error("expected admin Bearer after verified handshake")
		}
		fmt.Fprint(w, `{"controlMode":"online"}`)
	}))
	defer srv.Close()
	actual := fmt.Sprintf("%x", sha256.Sum256(srv.Certificate().Raw))
	wrong := strings.Repeat("0", 64)
	for _, tt := range []struct{ pin, code string }{{"", "pin_required"}, {wrong, "pin_mismatch"}} {
		c := makeClient(t, srv.URL, tt.pin)
		_, err := c.Ping(context.Background())
		var pinErr *client.PinError
		if !errors.As(err, &pinErr) || pinErr.Code != tt.code || pinErr.Actual != actual || pinErr.Expected != tt.pin {
			t.Fatalf("wrong pin failure: %#v (%v)", pinErr, err)
		}
		if requests.Load() != 0 {
			t.Fatal("untrusted connection sent HTTP")
		}
	}
	c := makeClient(t, srv.URL, strings.ToUpper(actual))
	if _, err := c.Info(context.Background()); err != nil || requests.Load() != 1 {
		t.Fatalf("pinned info: requests=%d, err=%v", requests.Load(), err)
	}
}

func TestTLSPinUsesOnlyCurrentLeaf(t *testing.T) {
	root := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "fixture root"}, IsCA: true,
		BasicConstraintsValid: true, KeyUsage: x509.KeyUsageCertSign}
	rootKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	rootDER, err := x509.CreateCertificate(rand.Reader, root, root, &rootKey.PublicKey, rootKey)
	if err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		name       string
		start, end time.Duration
		current    bool
	}{
		{"current", -time.Hour, time.Hour, true},
		{"expired", -2 * time.Hour, -time.Hour, false},
		{"not-yet-valid", time.Hour, 2 * time.Hour, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			now := time.Now()
			leaf := &x509.Certificate{SerialNumber: big.NewInt(2), Subject: pkix.Name{CommonName: "not-the-dial-host"},
				NotBefore: now.Add(tc.start), NotAfter: now.Add(tc.end), KeyUsage: x509.KeyUsageDigitalSignature}
			key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
			if err != nil {
				t.Fatal(err)
			}
			leafDER, err := x509.CreateCertificate(rand.Reader, leaf, root, &key.PublicKey, rootKey)
			if err != nil {
				t.Fatal(err)
			}
			var requests atomic.Int32
			srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				requests.Add(1)
				fmt.Fprint(w, `{}`)
			}))
			srv.TLS = &tls.Config{Certificates: []tls.Certificate{{Certificate: [][]byte{leafDER, rootDER}, PrivateKey: key}}}
			srv.StartTLS()
			defer srv.Close()

			pin := fmt.Sprintf("%x", sha256.Sum256(leafDER))
			rootPin := fmt.Sprintf("%x", sha256.Sum256(rootDER))
			_, err = makeClient(t, srv.URL, rootPin).Ping(context.Background())
			var pinErr *client.PinError
			if !errors.As(err, &pinErr) || pinErr.Code != "pin_mismatch" || pinErr.Actual != pin || requests.Load() != 0 {
				t.Fatalf("root used in place of leaf: %#v (%v)", pinErr, err)
			}
			_, err = makeClient(t, srv.URL, pin).Ping(context.Background())
			if tc.current {
				if err != nil || requests.Load() != 1 {
					t.Fatalf("current pinned leaf not accepted: %v", err)
				}
			} else if err == nil || errors.As(err, &pinErr) || requests.Load() != 0 {
				t.Fatalf("invalid dates did not reject a matching pin: %v", err)
			}
		})
	}
}

func TestAPIErrorsAndRedirects(t *testing.T) {
	var leaked atomic.Bool
	destination := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { leaked.Store(true) }))
	defer destination.Close()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/agent/api/health":
			w.WriteHeader(http.StatusServiceUnavailable)
			fmt.Fprint(w, `{"error":"主服务未在线"}`)
		case "/agent/api/info":
			http.Redirect(w, r, destination.URL, http.StatusTemporaryRedirect)
		default:
			fmt.Fprint(w, `not JSON`)
		}
	}))
	defer srv.Close()
	c := makeClient(t, srv.URL, "")
	_, err := c.Health(context.Background())
	var apiErr *client.APIError
	if !errors.As(err, &apiErr) || apiErr.Status != http.StatusServiceUnavailable || apiErr.Message != "主服务未在线" {
		t.Fatalf("503 lost: %#v (%v)", apiErr, err)
	}
	_, err = c.Info(context.Background())
	if !errors.As(err, &apiErr) || apiErr.Status != http.StatusTemporaryRedirect || leaked.Load() {
		t.Fatalf("redirect followed or status lost: %v", err)
	}
	if _, err := c.Ping(context.Background()); err == nil {
		t.Fatal("successful non-JSON Agent response accepted")
	}
}

func TestNoHTTPSProxyAndNoLocalhostDNS(t *testing.T) {
	var leaked atomic.Bool
	proxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { leaked.Store(true) }))
	defer proxy.Close()
	t.Setenv("HTTPS_PROXY", proxy.URL)
	t.Setenv("https_proxy", proxy.URL)
	t.Setenv("NO_PROXY", "")
	t.Setenv("no_proxy", "")
	c := makeClient(t, "https://192.0.2.1:1", "")
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	if _, err := c.Ping(ctx); err == nil || leaked.Load() {
		t.Fatalf("proxy unexpectedly used (err=%v)", err)
	}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { fmt.Fprint(w, `{}`) }))
	defer srv.Close()
	c = makeClient(t, strings.Replace(srv.URL, "127.0.0.1", "localhost", 1), "")
	if _, err := c.Ping(context.Background()); err != nil {
		t.Fatalf("loopback localhost call: %v", err)
	}
}

func TestLocalRequestValidationDoesNotSendHTTP(t *testing.T) {
	var requests atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { requests.Add(1) }))
	defer srv.Close()
	c := makeClient(t, srv.URL, "")
	for _, tt := range []struct {
		op string
		p  client.Params
	}{
		{"https://example.org", client.Params{}},
		{"replica.create", client.Params{}},
		{"datasource.get", client.Params{ID: "../zones"}},
		{"datasource.get", client.Params{ID: "test"}},
		{"datasource.get", client.Params{ID: "a\u0000b"}},
		{"zone.update", client.Params{ZoneID: "..", Body: json.RawMessage(`{}`)}},
		{"datasource.create", client.Params{Body: json.RawMessage(`[]`)}},
		{"datasource.create", client.Params{Body: json.RawMessage(`{} {}`)}},
		{"replica.recover", client.Params{ZoneID: "z1", ReplicaID: "r1", ExpectedDatasourceID: "d1"}},
		{"replica.recover", client.Params{ZoneID: "z1", ReplicaID: "r1", Body: json.RawMessage(`{"replicaId":"r2"}`)}},
	} {
		if _, err := c.Call(context.Background(), tt.op, tt.p); !errors.Is(err, client.ErrInvalidRequest) {
			t.Errorf("%s: want local validation error, got %v", tt.op, err)
		}
	}
	if requests.Load() != 0 {
		t.Fatal("invalid request sent HTTP")
	}
}

func TestNormalizeOriginAndPin(t *testing.T) {
	for _, tt := range []struct{ in, want string }{
		{"  HTTPS://Example.COM:443/  ", "https://example.com"},
		{"http://LOCALHOST:80", "http://localhost"},
		{"http://127.0.0.1:19091", "http://127.0.0.1:19091"},
		{"http://[::1]:19091/", "http://[::1]:19091"},
	} {
		if got, err := client.NormalizeURL(tt.in); got != tt.want || err != nil {
			t.Errorf("NormalizeURL(%q) = %q, %v; want %q", tt.in, got, err, tt.want)
		}
	}
	for _, raw := range []string{"https://example.org/a/..", "https://example.org//", "https://example.org?", "https://example.org#", "https://@example.org", "https://example.org:", "https://example.org:0", "https://example.org:65536", "https://[::1%25eth0]", "https://example.org\\foo", "https://example.org:80junk", "https://foo:443:994", "https://[localhost]"} {
		if _, err := client.NormalizeURL(raw); err == nil {
			t.Errorf("accepted invalid origin %q", raw)
		}
	}
	for _, raw := range []string{strings.Repeat("Ab", 32), strings.Repeat("aB:", 31) + "Ab", strings.Repeat("AB-", 31) + "ab", ""} {
		want := strings.Repeat("ab", 32)
		if raw == "" {
			want = ""
		}
		if got, err := client.NormalizePin(raw); err != nil || got != want {
			t.Errorf("NormalizePin(%q)=%q, %v; want %q", raw, got, err, want)
		}
	}
	for _, tt := range []struct{ raw, want string }{
		{strings.Repeat("ab", 32), strings.Repeat("AB:", 31) + "AB"},
		{"", ""},
	} {
		if got, err := client.FormatPin(tt.raw); err != nil || got != tt.want {
			t.Errorf("FormatPin(%q)=%q, %v; want %q", tt.raw, got, err, tt.want)
		}
	}
	for _, raw := range []string{"12", strings.Repeat("zz", 32), ":" + strings.Repeat("ab", 32), strings.Repeat("ab:", 31) + "ab-", "  "} {
		if _, err := client.NormalizePin(raw); err == nil {
			t.Errorf("accepted malformed pin %q", raw)
		}
	}
	for _, token := range []string{"", "before after", "a\r\nX: Y", "含"} {
		if _, err := client.New("http://127.0.0.1", token, ""); err == nil {
			t.Errorf("accepted invalid bearer token %q", token)
		}
	}
	if _, err := client.New("http://127.0.0.1", "admin-token", strings.Repeat("00", 32)); err == nil {
		t.Error("accepted a TLS pin on a cleartext origin")
	}
}

func makeClient(t *testing.T, addr, pin string) *client.Client {
	t.Helper()
	c, err := client.New(addr, "admin-token", pin)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(c.Close)
	return c
}

func TestLANHTTPClientBearerWithoutProxyOrRedirect(t *testing.T) {
	addrs, err := net.InterfaceAddrs()
	if err != nil {
		t.Fatal(err)
	}
	var listener net.Listener
	for _, addr := range addrs {
		ip, ok := addr.(*net.IPNet)
		if !ok || ip.IP.To4() == nil || ip.IP.IsLoopback() || ip.IP.IsLinkLocalUnicast() {
			continue
		}
		listener, err = net.Listen("tcp4", net.JoinHostPort(ip.IP.String(), "0"))
		if err == nil {
			break
		}
	}
	if listener == nil {
		t.Skip("no usable non-loopback IPv4 interface")
	}
	var followed atomic.Bool
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer admin-token" || r.TLS != nil {
			w.WriteHeader(401)
			return
		}
		switch r.URL.Path {
		case "/agent/api/ping":
			fmt.Fprint(w, `{"ok":true}`)
		case "/agent/api/info":
			http.Redirect(w, r, "/unexpected", http.StatusTemporaryRedirect)
		default:
			followed.Store(true)
			w.WriteHeader(418)
		}
	}))
	srv.Listener.Close()
	srv.Listener = listener
	srv.Start()
	t.Cleanup(srv.Close)
	var proxied atomic.Bool
	proxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { proxied.Store(true); w.WriteHeader(418) }))
	t.Cleanup(proxy.Close)
	t.Setenv("HTTP_PROXY", proxy.URL)
	t.Setenv("http_proxy", proxy.URL)
	t.Setenv("NO_PROXY", "")
	t.Setenv("no_proxy", "")
	c := makeClient(t, srv.URL, "")
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if _, err := c.Ping(ctx); err != nil {
		t.Fatal(err)
	}
	var api *client.APIError
	if _, err := c.Info(ctx); !errors.As(err, &api) || api.Status != http.StatusTemporaryRedirect || followed.Load() || proxied.Load() {
		t.Fatalf("redirect or proxy behavior: %v", err)
	}
}
