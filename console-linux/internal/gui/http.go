package gui

import (
	"crypto/subtle"
	"embed"
	"html/template"
	"io/fs"
	"mime"
	"net/http"
	"path"
	"strings"
	"sync"
	"time"

	"file-manager/console-linux/internal/profile"
	"file-manager/console-linux/internal/version"
)

//go:embed web/*
var webFiles embed.FS

var indexPage = template.Must(template.ParseFS(webFiles, "web/index.html"))

const (
	entrancePrefix = "/_enter/"
	entranceTTL    = 5 * time.Minute
)

const contentSecurityPolicy = "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; " +
	"font-src 'self'; connect-src 'self'; object-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"

type console struct {
	host        string
	origin      string
	cookieName  string
	session     string
	proof       string
	csrf        string
	revisionKey string

	entryMu       sync.Mutex
	ticket        string
	ticketExpires time.Time
	onRedeem      func()

	profilesMu sync.Mutex
	store      profile.Store
	selected   string
	installer  agentInstaller
}

func newConsole(host, config, selected string) *console {
	return &console{
		host:          host,
		origin:        "http://" + host,
		cookieName:    "fmctl_session_" + randomToken()[:12],
		session:       randomToken(),
		proof:         randomToken(),
		csrf:          randomToken(),
		revisionKey:   randomToken(),
		ticket:        randomToken(),
		ticketExpires: time.Now().Add(entranceTTL),
		store:         profile.Store{Path: config},
		selected:      selected,
	}
}

func secureEqual(got, want string) bool {
	return subtle.ConstantTimeCompare([]byte(got), []byte(want)) == 1
}

func (s *console) redeem(ticket string) bool {
	s.entryMu.Lock()
	defer s.entryMu.Unlock()
	if s.ticket == "" || !time.Now().Before(s.ticketExpires) || !secureEqual(ticket, s.ticket) {
		return false
	}
	s.ticket = ""
	return true
}

func (s *console) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	h := w.Header()
	h.Set("Cache-Control", "no-store")
	h.Set("Pragma", "no-cache")
	h.Set("Content-Security-Policy", contentSecurityPolicy)
	h.Set("Referrer-Policy", "no-referrer")
	h.Set("X-Content-Type-Options", "nosniff")
	h.Set("X-Frame-Options", "DENY")
	h.Set("Cross-Origin-Resource-Policy", "same-origin")

	if r.Host != s.host {
		writeError(w, http.StatusForbidden, "invalid_host", "请求的 Host 无效。")
		return
	}
	if ticket, ok := strings.CutPrefix(r.URL.Path, entrancePrefix); ok {
		if r.Method != http.MethodGet || !s.redeem(ticket) {
			writeError(w, http.StatusUnauthorized, "session_required", "一次性入口已使用、无效或过期，请重新启动控制台。")
			return
		}
		if s.onRedeem != nil {
			s.onRedeem()
		}
		http.SetCookie(w, &http.Cookie{
			Name: s.cookieName, Value: s.session, Path: "/", HttpOnly: true, SameSite: http.SameSiteStrictMode,
		})
		w.Header().Set("Location", "/#session="+s.proof)
		w.WriteHeader(http.StatusSeeOther)
		return
	}
	if r.URL.Path == "/local-api" || strings.HasPrefix(r.URL.Path, "/local-api/") {
		cookies := r.CookiesNamed(s.cookieName)
		if len(cookies) != 1 || !secureEqual(cookies[0].Value, s.session) {
			writeError(w, http.StatusUnauthorized, "session_required", "请从控制台启动时提供的一次性入口打开页面。")
			return
		}
		s.serveAPI(w, r)
		return
	}
	// A file:// handoff can open the shell through a cross-site redirect
	// before Chrome sends the Strict cookie. Static files carry no session data.
	serveAsset(w, r)
}

func (s *console) serveAPI(w http.ResponseWriter, r *http.Request) {
	// Cookies are not scoped to a port. The page proof is scoped to this
	// origin and complements the HttpOnly cookie on every local API request.
	proof := r.Header.Values("X-FMCTL-Session")
	if len(proof) != 1 || !secureEqual(proof[0], s.proof) {
		writeError(w, http.StatusUnauthorized, "session_required", "本控制台会话证明无效，请重新打开一次性入口。")
		return
	}
	origin := r.Header.Values("Origin")
	if (len(origin) > 0 || r.Method == http.MethodPost) && (len(origin) != 1 || origin[0] != s.origin) {
		writeError(w, http.StatusForbidden, "invalid_origin", "请求的 Origin 无效。")
		return
	}
	if site := r.Header.Get("Sec-Fetch-Site"); site == "same-site" || site == "cross-site" {
		writeError(w, http.StatusForbidden, "invalid_origin", "只接受来自本控制台页面的请求。")
		return
	}
	if r.Method == http.MethodPost {
		values := r.Header.Values("X-FMCTL-CSRF")
		if len(values) != 1 || !secureEqual(values[0], s.csrf) {
			writeError(w, http.StatusForbidden, "invalid_csrf", "请求的 CSRF 令牌无效。")
			return
		}
	}
	switch r.URL.Path {
	case "/local-api/profiles":
		if r.Method == http.MethodGet {
			s.profiles(w)
			return
		}
		w.Header().Set("Allow", http.MethodGet)
	case "/local-api/profile":
		if r.Method == http.MethodPost {
			s.changeProfile(w, r)
			return
		}
		w.Header().Set("Allow", http.MethodPost)
	case "/local-api/agent-install", "/local-api/agent-install-cmd":
		if r.Method == http.MethodPost {
			s.serveAgentInstall(w, r, r.URL.Path == "/local-api/agent-install-cmd")
			return
		}
		w.Header().Set("Allow", http.MethodPost)
	case "/local-api/call":
		if r.Method == http.MethodPost {
			s.call(w, r)
			return
		}
		w.Header().Set("Allow", http.MethodPost)
	default:
		writeError(w, http.StatusNotFound, "not_found", "本地 API 不存在。")
		return
	}
	writeError(w, http.StatusMethodNotAllowed, "method_not_allowed", "不支持该请求方法。")
}

func serveAsset(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		w.Header().Set("Allow", "GET, HEAD")
		writeError(w, http.StatusMethodNotAllowed, "method_not_allowed", "不支持该请求方法。")
		return
	}
	name := strings.TrimPrefix(r.URL.Path, "/")
	if name == "" {
		name = "index.html"
	}
	if !fs.ValidPath(name) || name == "." {
		http.NotFound(w, r)
		return
	}
	if name == "index.html" {
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		indexPage.Execute(w, version.Release)
		return
	}
	content, err := webFiles.ReadFile("web/" + name)
	if err != nil {
		http.NotFound(w, r)
		return
	}
	contentType := mime.TypeByExtension(path.Ext(name))
	if contentType == "" {
		contentType = http.DetectContentType(content)
	}
	w.Header().Set("Content-Type", contentType)
	w.Write(content)
}
