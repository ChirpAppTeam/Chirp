package httpserver

import (
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"testing"
)

func TestServeHomeLanguage(t *testing.T) {
	t.Parallel()
	tests := []struct {
		name   string
		accept string
		want   string
	}{
		{"Chinese", "zh", "zh-CN"},
		{"Mainland China", "zh-CN,zh;q=0.9,en;q=0.8", "zh-CN"},
		{"Traditional Chinese", "zh-Hant-HK,en;q=0.8", "zh-CN"},
		{"case insensitive", "ZH-tw", "zh-CN"},
		{"highest weight", "en;q=0.5,zh-Hans;q=0.9", "zh-CN"},
		{"Chinese first in tie", "zh-SG,en", "zh-CN"},
		{"English first in tie", "en,zh", "en"},
		{"English", "en-US,zh;q=0.9", "en"},
		{"other language first", "fr-FR,zh-CN;q=0.9", "en"},
		{"English in Hong Kong", "en-HK", "en"},
		{"no language inferred from region", "und-CN", "en"},
		{"excluded Chinese", "zh;q=0", "en"},
		{"wildcard", "*", "en"},
		{"missing", "", "en"},
		{"malformed", "zh;q=invalid", "en"},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			t.Parallel()
			r := httptest.NewRequest(http.MethodGet, "/", nil)
			if tt.accept != "" {
				r.Header.Set("Accept-Language", tt.accept)
			}
			w := httptest.NewRecorder()
			if !serveHome(w, r) || w.Code != http.StatusOK {
				t.Fatalf("GET / not served successfully, status %d", w.Code)
			}
			if got := w.Header().Get("Content-Language"); got != tt.want {
				t.Errorf("Content-Language = %q, want %q", got, tt.want)
			}
			if got := w.Header().Get("Vary"); got != "Accept-Language" {
				t.Errorf("Vary = %q, want Accept-Language", got)
			}
			body := w.Body.String()
			if !strings.Contains(body, `<html lang="`+tt.want+`">`) {
				t.Errorf("missing HTML language %q", tt.want)
			}
			if strings.Contains(body, "开发者留言") != (tt.want == "zh-CN") ||
				strings.Contains(body, "A note from the developer") != (tt.want == "en") {
				t.Errorf("content does not match the selected language %q", tt.want)
			}
		})
	}
}

func TestServeHomeContent(t *testing.T) {
	t.Parallel()
	for lang, page := range homePages {
		body := string(page)
		for _, want := range []string{
			`href="https://github.com/YouZiFeiLe/Chirp"`, `href="https://chirp.youzifeile.com/"`,
			`<svg role="img"`,
			`href="#architecture"`, `id="architecture"`, `href="#note"`, `id="note"`,
			`value="voice"`, `value="control"`, "OpenMLS", "LiveKit", "TLS 1.3", "AES-256-GCM",
		} {
			if !strings.Contains(body, want) {
				t.Errorf("%s homepage missing %q", lang, want)
			}
		}
		for _, unwanted := range []string{`id="join"`, `id="faq"`, "ZgotmplZ"} {
			if strings.Contains(body, unwanted) {
				t.Errorf("%s homepage contains %q", lang, unwanted)
			}
		}
	}
}

func TestServeHomeAssets(t *testing.T) {
	t.Parallel()
	assets, err := homeFiles.ReadDir("home/assets")
	if err != nil {
		t.Fatal(err)
	}
	for _, asset := range assets {
		path := "/assets/" + asset.Name()
		w := httptest.NewRecorder()
		if !serveHome(w, httptest.NewRequest(http.MethodGet, path, nil)) || w.Code != http.StatusOK || w.Body.Len() == 0 {
			t.Errorf("GET %s did not serve the embedded asset", path)
		}
	}
	for _, path := range []string{"/assets/", "/assets/unknown.webp", "/diagram.svg", "/index.html"} {
		if serveHome(httptest.NewRecorder(), httptest.NewRequest(http.MethodGet, path, nil)) {
			t.Errorf("unexpected public route %s", path)
		}
	}
}

func TestServeHomeHead(t *testing.T) {
	t.Parallel()
	get := httptest.NewRequest(http.MethodGet, "/", nil)
	get.Header.Add("Accept-Language", "de;q=0.5")
	get.Header.Add("Accept-Language", "zh-Hans")
	page := httptest.NewRecorder()
	serveHome(page, get)

	head := get.Clone(t.Context())
	head.Method = http.MethodHead
	w := httptest.NewRecorder()
	if !serveHome(w, head) || w.Code != http.StatusOK || w.Body.Len() != 0 {
		t.Fatalf("HEAD / returned status %d with %d body bytes", w.Code, w.Body.Len())
	}
	if w.Header().Get("Content-Language") != "zh-CN" ||
		w.Header().Get("Content-Length") != strconv.Itoa(page.Body.Len()) {
		t.Errorf("HEAD did not describe the Chinese page: %v", w.Header())
	}
}
