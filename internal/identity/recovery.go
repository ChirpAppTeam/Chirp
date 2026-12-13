package identity

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/hmac"
	"crypto/rand"

	"golang.org/x/crypto/argon2"
)

func recoverySize(kind string) int {
	switch kind {
	case "chirpkey":
		return 96
	case "chirproot":
		return 32
	}
	return 0
}

func recoveryCipher(password, salt []byte) (cipher.AEAD, error) {
	if len(password) < 16 || len(password) > 1024 || len(salt) != 16 {
		return nil, ErrInvalid
	}
	k := argon2.IDKey(password, salt, 3, 65536, 4, 32)
	defer clear(k)
	block, err := aes.NewCipher(k)
	if err != nil {
		return nil, err
	}
	return cipher.NewGCM(block)
}

// Backup encrypts a 32-byte root seed. Account backups append the 32-byte
// sync key and 32-byte account ID, in that order. The first six fields form the AAD.
func (s Site) Backup(kind string, password, secret []byte) ([]byte, error) {
	if !s.valid() || len(secret) == 0 || len(secret) != recoverySize(kind) {
		return nil, ErrInvalid
	}
	salt, nonce := make([]byte, 16), make([]byte, 12)
	rand.Read(salt)
	rand.Read(nonce)
	aead, err := recoveryCipher(password, salt)
	if err != nil {
		return nil, err
	}
	h := []any{2, kind, s.SID[:], s.Origin, salt, nonce}
	ct := aead.Seal(nil, nonce, secret, encode(h))
	wire := encode(append(h, ct))
	check, err := s.Restore(kind, password, wire)
	defer clear(check)
	if err != nil || !hmac.Equal(secret, check) {
		return nil, ErrInvalid
	}
	return wire, nil
}

func (s Site) Restore(kind string, password, wire []byte) ([]byte, error) {
	h, err := unpack(wire, 7)
	if err != nil || !s.valid() || recoverySize(kind) == 0 || h[0] != uint64(2) || h[1] != kind ||
		!bytes.Equal(blob(h[2]), s.SID[:]) || h[3] != s.Origin {
		return nil, ErrInvalid
	}
	salt, nonce, ct := blob(h[4]), blob(h[5]), blob(h[6])
	if len(nonce) != 12 || len(ct) != recoverySize(kind)+16 {
		return nil, ErrInvalid
	}
	aead, err := recoveryCipher(password, salt)
	if err != nil {
		return nil, err
	}
	plain, err := aead.Open(nil, nonce, ct, encode(h[:6]))
	if err != nil {
		return nil, ErrInvalid
	}
	return plain, nil
}
