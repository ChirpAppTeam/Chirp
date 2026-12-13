package store

import (
	"context"
	"crypto/rand"
	"database/sql"
	"fmt"
	"regexp"
	"strings"
	"unicode"

	"golang.org/x/text/cases"
	"golang.org/x/text/unicode/norm"
)

var ErrReservedNickname = fmt.Errorf("%w: reserved nickname", ErrInvalidName)

type nickname struct {
	name string
	key  string
}

// Keep the member's spelling for display and use a separate comparison key.
func parseNickname(input string) (nickname, error) {
	name := strings.TrimSpace(input)
	if !validName(name) || strings.ContainsFunc(name, func(r rune) bool {
		return unicode.In(r, unicode.Bidi_Control, unicode.Zl, unicode.Zp)
	}) {
		return nickname{}, ErrInvalidName
	}
	visible := strings.Map(func(r rune) rune {
		if r == '\u2800' || unicode.In(r, unicode.Cf, unicode.Variation_Selector, unicode.Other_Default_Ignorable_Code_Point) {
			return -1
		}
		return r
	}, name)
	key := cases.Fold().String(norm.NFKC.String(visible))
	key = strings.Join(strings.Fields(key), " ")
	if !strings.ContainsFunc(key, func(r rune) bool { return !unicode.IsSpace(r) && !unicode.IsMark(r) }) {
		return nickname{}, ErrInvalidName
	}
	if reservedNickname(key) {
		return nickname{}, ErrReservedNickname
	}
	return nickname{name, key}, nil
}

// Only the impersonation check strips decorations and common lookalikes.
// Ordinary nicknames can still differ by accents, punctuation and digits.
var (
	nicknameLink = regexp.MustCompile(`://|www\.|t\.me/|[a-z0-9-]+\.(com|net|org|cn|io|xyz|top|vip)([^a-z0-9]|$)`)
	chineseRole  = regexp.MustCompile(`管理[员員]|官方|客服|站[长長]|群主|版主|系[统統](通知|消息|公告|助手)|^系[统統][0-9]*$`)
	roleWord     = regexp.MustCompile(`(^|[^a-z])(admin(istrator)?|sysadmin|superadmin|root|system|moderator|official|support|staff|owner|webmaster|helpdesk|customerservice)([^a-z]|$)`)
	roleLabel    = regexp.MustCompile(`^admin|admin(istrator)?([^a-z]|$)|^chirp([0-9]*$|admin|support|official|staff|team|system)`)
	lookalikes   = strings.NewReplacer("а", "a", "α", "a", "і", "i", "ı", "i", "ο", "o", "о", "o", "ѕ", "s")
	substitutes  = strings.NewReplacer("@", "a", "!", "i", "4", "a", "1", "i", "0", "o", "3", "e", "5", "s")
)

func reservedNickname(key string) bool {
	if nicknameLink.MatchString(strings.ReplaceAll(key, " ", "")) {
		return true
	}
	plain := strings.Map(func(r rune) rune {
		if unicode.IsMark(r) {
			return -1
		}
		return r
	}, norm.NFKD.String(lookalikes.Replace(key)))
	for _, spelling := range []string{plain, substitutes.Replace(plain)} {
		compact := strings.Map(func(r rune) rune {
			if unicode.IsLetter(r) || unicode.IsDigit(r) {
				return r
			}
			return -1
		}, spelling)
		if roleWord.MatchString(spelling) || roleWord.MatchString(compact) || roleLabel.MatchString(compact) || chineseRole.MatchString(compact) {
			return true
		}
	}
	return false
}

func randomNickname() nickname {
	for {
		// rand.Text uses the ASCII base32 alphabet. Require both character classes.
		name := rand.Text()[:8]
		if !strings.ContainsFunc(name, unicode.IsLetter) || !strings.ContainsFunc(name, unicode.IsDigit) {
			continue
		}
		if n, err := parseNickname(name); err == nil {
			return n
		}
	}
}

// The caller holds BEGIN IMMEDIATE through the subsequent INSERT or UPDATE.
// An empty request always generates a fresh name, even for the current owner.
func availableNickname(ctx context.Context, tx *sql.Tx, owner string, requested nickname) (nickname, error) {
	for {
		if requested.key == "" {
			requested = randomNickname()
			owner = ""
		}
		var taken bool
		err := tx.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM members WHERE display_name_key=? AND id<>?)", requested.key, owner).Scan(&taken)
		if err != nil {
			return nickname{}, err
		}
		if !taken {
			return requested, nil
		}
		requested = nickname{}
	}
}
