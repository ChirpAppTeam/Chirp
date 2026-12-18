package httpserver

import (
	"bytes"
	"embed"
	"html/template"
	"net/http"
	"strings"
	"time"

	"golang.org/x/text/language"
)

//go:embed home/index.html home/diagram.svg home/assets
var homeFiles embed.FS

// Render both versions once. Requests only select between the two static pages.
var homePages = renderHomePages()

func renderHomePages() map[string][]byte {
	page := template.Must(template.ParseFS(homeFiles, "home/index.html", "home/diagram.svg"))
	pages := make(map[string][]byte)
	for _, lang := range []string{"en", "zh-CN"} {
		var buf bytes.Buffer
		if err := page.Execute(&buf, lang); err != nil {
			panic(err)
		}
		pages[lang] = buf.Bytes()
	}
	return pages
}

func homeLanguage(accept string) string {
	// The highest-priority language decides, even when it isn't one we offer.
	tags, _, err := language.ParseAcceptLanguage(accept)
	if err == nil && len(tags) > 0 {
		base, _, _ := tags[0].Raw()
		if base.String() == "zh" {
			return "zh-CN"
		}
	}
	return "en"
}

func serveHome(w http.ResponseWriter, r *http.Request) bool {
	switch r.URL.Path {
	case "/":
		lang := homeLanguage(strings.Join(r.Header.Values("Accept-Language"), ","))
		w.Header().Add("Vary", "Accept-Language")
		w.Header().Set("Content-Language", lang)
		w.Header().Set("Cache-Control", "no-cache")
		w.Header().Set("Content-Security-Policy", "default-src 'none'; img-src 'self'; style-src 'self'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'")
		http.ServeContent(w, r, "index.html", time.Time{}, bytes.NewReader(homePages[lang]))
	case "/assets/coast.css", "/assets/chirp.png", "/assets/app-icon.png",
		"/assets/horizon.webp", "/assets/horizon-night.webp", "/assets/cape.webp", "/assets/cape-night.webp":
		w.Header().Set("Cache-Control", "public, max-age=3600")
		http.ServeFileFS(w, r, homeFiles, "home"+r.URL.Path)
	default:
		return false
	}
	return true
}
