// A private, disposable gateway for the JVM interop test. No fixture HTTP routes.
// Only the parent process receives the test TLS certificate and controls bootstrap.
package main

import (
	"bufio"
	"context"
	"crypto/rand"
	"encoding/base64"
	"fmt"
	"log/slog"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/authorization"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/httpserver"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/store"
)

func must[T any](v T, err error) T {
	if err != nil {
		panic(err)
	}
	return v
}
func main() {
	dir := must(os.MkdirTemp("", "chirp-android-test-"))
	defer os.RemoveAll(dir)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	db := must(store.Open(ctx, filepath.Join(dir, "test.db")))
	defer db.Close()
	srv := httptest.NewUnstartedServer(nil)
	defer srv.Close()
	pw := make([]byte, 32)
	rand.Read(pw)
	site := must(authorization.Init(ctx, db, "https://"+srv.Listener.Addr().String(), filepath.Join(dir, "test.chirproot"), pw))
	clear(pw)
	keys := must(authorization.Load(ctx, db))
	gateway := must(httpserver.NewGateway(ctx, db, keys, slog.Default()))
	defer gateway.Close()
	srv.Config.Handler = gateway
	srv.StartTLS()
	fmt.Println(authorization.Invite(site))
	fmt.Println(base64.StdEncoding.EncodeToString(srv.Certificate().Raw))
	in := bufio.NewScanner(os.Stdin)
	for in.Scan() {
		fields := strings.Fields(in.Text())
		if len(fields) != 2 {
			return
		}
		err := db.Bootstrap(ctx, site.Site, fields[0], fields[1])
		if err != nil {
			panic(err)
		}
		fmt.Println("approved")
	}
}
