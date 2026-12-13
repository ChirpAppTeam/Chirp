package config

import "os"

func env(name, fallback string) string {
	if v := os.Getenv(name); v != "" {
		return v
	}
	return fallback
}

func ListenAddr() string { return env("CHIRP_LISTEN_ADDR", "127.0.0.1:18115") }
