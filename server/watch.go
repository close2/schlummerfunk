package main

import (
	"embed"
	"io/fs"
	"net/http"
)

// The page for browsers and TVs. It only watches; everything about it is in watch/app.js.
//
//go:embed watch
var watchFiles embed.FS

func watchPage() http.Handler {
	files, _ := fs.Sub(watchFiles, "watch")
	serve := http.StripPrefix("/watch/", http.FileServerFS(files))
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		h := w.Header()
		// Nothing from elsewhere: this page can see the child.
		h.Set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; connect-src 'self' ws: wss:; media-src blob:; "+
			"base-uri 'none'; form-action 'none'; frame-ancestors 'none'")
		h.Set("X-Content-Type-Options", "nosniff")
		h.Set("Referrer-Policy", "no-referrer")
		h.Set("Cache-Control", "no-cache")
		serve.ServeHTTP(w, r)
	})
}
