package config

import (
	"testing"
	"time"
)

func TestRoomWaiting(t *testing.T) {
	const idle, build = "CHIRP_ROOM_WAIT_IDLE", "CHIRP_ROOM_WAIT_BUILD"
	t.Setenv(idle, "")
	t.Setenv(build, "")
	if got, err := RoomWaiting(); err != nil || got.Idle != 5*time.Minute || got.Build != 3*time.Minute {
		t.Fatal("default waiting periods", got, err)
	}
	t.Setenv(idle, "10s")
	t.Setenv(build, "2m30s")
	if got, err := RoomWaiting(); err != nil || got.Idle != 10*time.Second || got.Build != 150*time.Second {
		t.Fatal("configured waiting periods", got, err)
	}
	for _, name := range []string{idle, build} {
		t.Run(name, func(t *testing.T) {
			for _, value := range []string{"bad", "0", "-1m", "1s"} {
				t.Setenv(name, value)
				if _, err := RoomWaiting(); err == nil {
					t.Fatalf("accepted %q", value)
				}
			}
		})
	}
}
