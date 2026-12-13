package config

import (
	"fmt"
	"time"
)

type RoomTimeouts struct {
	Idle, Build time.Duration
}

func RoomWaiting() (RoomTimeouts, error) {
	// Leave at least one coordinator tick for the pre-expiry notification.
	read := func(name, fallback string) (time.Duration, error) {
		d, err := time.ParseDuration(env(name, fallback))
		if err != nil || d < 2*time.Second {
			return 0, fmt.Errorf("%s must be a duration of at least 2s", name)
		}
		return d, nil
	}
	idle, err := read("CHIRP_ROOM_WAIT_IDLE", "5m")
	if err != nil {
		return RoomTimeouts{}, err
	}
	build, err := read("CHIRP_ROOM_WAIT_BUILD", "3m")
	return RoomTimeouts{Idle: idle, Build: build}, err
}
