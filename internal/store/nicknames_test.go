package store

import (
	"errors"
	"strings"
	"testing"
)

func TestNicknamePolicy(t *testing.T) {
	t.Parallel()
	for _, name := range []string{
		"admin", " AdMiN ", "ＡＤＭＩＮ", "Administrator", "admin_01", "【Admin】Alice",
		"a.d-m i n", "ad\u200bmin", "аdmіn", "adm1n", "@dm!n", "ROOT", "System", "Chirp Support", "Chirp",
		"Moderator", "Official", "管理员", "管 理 員", "官方认证", "客服小林", "系统通知",
		"https://example.org", "ｗｗｗ.example.org", "t.me/example", "login.example.com",
	} {
		t.Run(name, func(t *testing.T) {
			if _, err := parseNickname(name); !errors.Is(err, ErrReservedNickname) {
				t.Fatalf("reserved nickname %q: %v", name, err)
			}
		})
	}
	for _, input := range []string{" ", "x\ny", "x\u2028y", "\u202eAlice", "\u200b", "\u2800", "\u0301", strings.Repeat("林", 81)} {
		if _, err := parseNickname(input); !errors.Is(err, ErrInvalidName) {
			t.Errorf("invalid nickname %q: %v", input, err)
		}
	}
	for _, name := range []string{"小林", "Badminton", "Élodie", "小林 👩‍💻", "🍊", "A.B", strings.Repeat("林", 80)} {
		n, err := parseNickname("  " + name + "　")
		if err != nil || n.name != name {
			t.Errorf("ordinary nickname %q became %q: %v", name, n.name, err)
		}
	}
}
