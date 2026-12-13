package main

import (
	"bytes"
	"crypto"
	"crypto/mldsa"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/binary"
	"fmt"
	"io"
	"math/big"
	"net"
	"slices"
	"testing"
	"time"

	"gitlab.youzifeile.cn/chirp/chirp-go/internal/identity"
	"gitlab.youzifeile.cn/chirp/chirp-go/internal/testv6"
)

func private(n byte) *mldsa.PrivateKey { return must(mldsa.NewPrivateKey(mldsa.MLDSA87(), seed(n))) }
func certificate(now time.Time, name string, issuer, online byte, expired bool) ([]byte, tls.Certificate) {
	root := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "Chirp test root"},
		NotBefore: now.Add(-72 * time.Hour), NotAfter: now.Add(24 * time.Hour), IsCA: true, BasicConstraintsValid: true,
		KeyUsage: x509.KeyUsageCertSign, SignatureAlgorithm: x509.MLDSA87}
	ca, key := private(issuer), private(online)
	der := must(x509.CreateCertificate(rand.Reader, root, root, ca.Public(), ca))
	leaf := &x509.Certificate{SerialNumber: big.NewInt(2), DNSNames: []string{name},
		NotBefore: now.Add(-48 * time.Hour), NotAfter: now.Add(time.Hour), KeyUsage: x509.KeyUsageDigitalSignature,
		ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}, SignatureAlgorithm: x509.MLDSA87}
	if expired {
		leaf.NotAfter = now.Add(-time.Hour)
	}
	wire := must(x509.CreateCertificate(rand.Reader, leaf, root, key.Public(), ca))
	return der, tls.Certificate{Certificate: [][]byte{wire}, PrivateKey: key, SupportedSignatureAlgorithms: []tls.SignatureScheme{tls.MLDSA87}}
}

func checkHello(h *tls.ClientHelloInfo) (*tls.Config, error) {
	if !slices.Equal(h.SupportedVersions, []uint16{tls.VersionTLS13}) ||
		!slices.Equal(h.SupportedCurves, []tls.CurveID{tls.MLKEM1024}) ||
		!slices.Equal(h.SignatureSchemes, []tls.SignatureScheme{tls.MLDSA87}) ||
		!slices.Equal(h.CipherSuites, []uint16{tls.TLS_AES_256_GCM_SHA384}) ||
		h.ServerName != "fixture.test" {
		return nil, fmt.Errorf("unexpected ClientHello versions %x groups %x signatures %x suites %x", h.SupportedVersions, h.SupportedCurves, h.SignatureSchemes, h.CipherSuites)
	}
	for _, ext := range []uint16{35, 41, 42} {
		if slices.Contains(h.Extensions, ext) {
			return nil, fmt.Errorf("ticket, PSK or early data extension %d", ext)
		}
	}
	return nil, nil
}

// Keep a valid leaf and chain, but corrupt the actual TLS CertificateVerify.
type badHandshakeSigner struct{ crypto.Signer }

func (s badHandshakeSigner) Sign(r io.Reader, msg []byte, opts crypto.SignerOpts) ([]byte, error) {
	signature, err := s.Signer.Sign(r, msg, opts)
	if err != nil {
		return nil, err
	}
	return corrupt(signature), nil
}

type handshake struct {
	state tls.ConnectionState
	err   error
}

func readRecord(t *testing.T, conn net.Conn) []byte {
	t.Helper()
	var h [5]byte
	if _, err := io.ReadFull(conn, h[:]); err != nil {
		t.Fatal(err)
	}
	body := make([]byte, binary.BigEndian.Uint16(h[3:]))
	if _, err := io.ReadFull(conn, body); err != nil {
		t.Fatal(err)
	}
	return append(h[:], body...)
}

// The server runs only on net.Pipe. Feed each actual TLS record in fragments
// through the same ABI used for application data, including split headers.
func exchange(t *testing.T, c *testv6.Bridge, cert tls.Certificate, bad, alter bool) []byte {
	t.Helper()
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()
	if err := a.SetDeadline(time.Now().Add(15 * time.Second)); err != nil {
		t.Fatal(err)
	}
	if err := b.SetDeadline(time.Now().Add(15 * time.Second)); err != nil {
		t.Fatal(err)
	}
	var offered tls.SignatureScheme
	srv := tls.Server(b, &tls.Config{
		Certificates: []tls.Certificate{cert}, MinVersion: tls.VersionTLS13, MaxVersion: tls.VersionTLS13,
		CurvePreferences: []tls.CurveID{tls.MLKEM1024}, SessionTicketsDisabled: true,
		ClientAuth: tls.NoClientCert, NextProtos: []string{"h2"}, GetConfigForClient: func(hello *tls.ClientHelloInfo) (*tls.Config, error) {
			cfg, err := checkHello(hello)
			if err == nil {
				offered = hello.SignatureSchemes[0]
			}
			return cfg, err
		},
	})
	done := make(chan handshake, 1)
	go func() {
		err := srv.Handshake()
		done <- handshake{srv.ConnectionState(), err}
		if err != nil {
			b.Close()
		}
	}()
	c.Reject(24)
	c.Reject(23, []byte("early"))
	if _, err := a.Write(c.OK(22)); err != nil {
		t.Fatal(err)
	}
	var binding []byte
	for len(binding) == 0 {
		record := readRecord(t, a)
		if record[0] == 21 {
			t.Fatalf("unexpected server alert %x (%v)", record, (<-done).err)
		}
		if alter && record[0] == 23 {
			record = corrupt(record)
		}
		for _, piece := range [][]byte{record[:1], record[1:4], record[4:]} {
			plain, ok := c.Call(21, piece)
			if !ok {
				if !bad {
					t.Fatalf("Rust rejected TLS handshake: %s", plain)
				}
				c.Reject(24)
				c.Reject(22)
				return nil
			}
			if len(plain) != 0 {
				t.Fatal("plaintext before handshake")
			}
		}
		if x, ok := c.Call(24); ok {
			binding = x
		}
	}
	// net.Pipe has no buffering. Send the compatibility CCS and Finished
	// together once the server has finished writing its first flight.
	if _, err := a.Write(c.OK(22)); err != nil {
		t.Fatal(err)
	}
	if bad {
		t.Fatal("invalid TLS peer accepted")
	}
	result := <-done
	if result.err != nil {
		t.Fatal(result.err)
	}
	s := result.state
	if !s.HandshakeComplete || s.DidResume || s.Version != tls.VersionTLS13 || s.CurveID != tls.MLKEM1024 ||
		s.CipherSuite != tls.TLS_AES_256_GCM_SHA384 || len(s.PeerCertificates) != 0 || s.NegotiatedProtocol != "h2" {
		t.Fatal("unexpected negotiated state")
	}
	ctx := must(site.ExporterContext())
	equal(t, binding, must(s.ExportKeyingMaterial(identity.ExporterLabel, ctx, 48)))
	if len(binding) != 48 || bytes.Equal(binding, must(s.ExportKeyingMaterial(identity.ExporterLabel, corrupt(ctx), 48))) {
		t.Fatal("exporter context mismatch")
	}
	t.Logf("TLS 1.3 group 0x%04x, signature 0x%04x, suite 0x%04x, exporter matched all %d bytes", uint16(s.CurveID), uint16(offered), s.CipherSuite, len(binding))
	payload := []byte{0, 255, 0, 1}
	wire := c.OK(23, payload)
	sent := make(chan error, 1)
	go func() { _, err := a.Write(wire); sent <- err }()
	buf := make([]byte, len(payload))
	if _, err := io.ReadFull(srv, buf); err != nil {
		t.Fatal(err)
	}
	if err := <-sent; err != nil {
		t.Fatal(err)
	}
	equal(t, buf, payload)
	go func() { _, err := srv.Write(payload); sent <- err }()
	equal(t, c.OK(21, readRecord(t, a)), payload)
	if err := <-sent; err != nil {
		t.Fatal(err)
	}
	return binding
}

func testTLS(t *testing.T, exe string, device []byte) {
	now := time.Now()
	root, cert := certificate(now, "fixture.test", 1, 2, false)
	expiry := uint64(now.Unix() + 3600)
	d := must(site.Delegate(seed(1), 7, uint64(now.Unix()-60), expiry, signing(2)))
	m := must(site.Manifest(seed(2), 7, d))
	pin := identity.Hash(signing(1))
	init := func(c *testv6.Bridge) { equal(t, c.OK(20, pin, signing(1), root, d, m, scalar(7)), scalar(7)) }
	t.Run("NativeStatusRequiresAuthenticatedTunnel", func(t *testing.T) {
		c := launch(t, exe)
		status := identity.DeviceStatus{Account: id(4), Device: id(5), Root: signing(3), Chain: [][]byte{device}, Revision: 9}
		issued := uint64(time.Now().Unix())
		nonce := seed(77)
		sign := func(key byte, g, at uint64) []byte { return must(site.SignStatus(private(key), g, nonce, at, status)) }
		wire := sign(2, 7, issued)
		args := [][]byte{wire, seed(4), seed(5), signing(3), nonce, scalar(9)}
		c.Reject(27, args...)
		init(c)
		c.Reject(27, args...)
		c.Reject(28)
		exchange(t, c, cert, false, false)
		equal(t, c.OK(28), scalar(expiry))
		equal(t, c.OK(27, args...), pack(7, 9, issued, issued+20, issued+60, false, false, []any{seed(4), signing(3), status.Chain}, nil))
		for i := 1; i < len(args); i++ {
			bad := slices.Clone(args)
			bad[i] = corrupt(args[i])
			if i == 5 {
				bad[i] = scalar(10)
			}
			c.Reject(27, bad...)
		}
		for _, bad := range [][]byte{corrupt(wire), sign(8, 7, issued), sign(2, 6, issued), sign(2, 7, issued-60), sign(2, 7, issued+120)} {
			c.Reject(27, bad, args[1], args[2], args[3], nonce, scalar(9))
		}
		status.Chain = [][]byte{corrupt(device)}
		c.Reject(27, sign(2, 7, issued), args[1], args[2], args[3], nonce, scalar(9))
		// A valid online signature cannot substitute for the member signature.
		status.Chain = [][]byte{device}
		child := must(site.Issue(id(4), signing(3), status.Chain, seed(10), id(6), keys(20)))
		status.SignerChain = [][]byte{device, child}
		issuer := must(site.VerifyChain(id(4), signing(3), status.SignerChain))
		target := must(site.VerifyChain(id(4), signing(3), status.Chain))
		status.DeviceRevoked = true
		status.Revocation = must(issuer.Revoke(seed(20), target))
		equal(t, c.OK(27, sign(2, 7, issued), args[1], args[2], args[3], nonce, scalar(9)),
			pack(7, 9, issued, issued+20, issued+60, false, true, []any{seed(4), signing(3), status.Chain}, identity.Hash(child)))
		status.Revocation = corrupt(status.Revocation)
		c.Reject(27, sign(2, 7, issued), args[1], args[2], args[3], nonce, scalar(9))
		c.OK(26)
		c.Reject(27, args...)
		c.Reject(28)
	})
	t.Run("TLS13ExporterAndBoundKEMLogin", func(t *testing.T) {
		c := launch(t, exe)
		init(c)
		binding := exchange(t, c, cert, false, false)
		dev := must(site.VerifyChain(id(4), signing(3), [][]byte{device}))
		ct, want, err := dev.Challenge(binding)
		if err != nil {
			t.Fatal(err)
		}
		response := c.OK(25, bundle(device), repeat(11, 64), ct)
		if identity.VerifyLogin(want, response) != nil {
			t.Fatal("login MAC mismatch")
		}
		equal(t, want, must(dev.LoginMAC(must(kem(11).Decapsulate(ct)), binding)))
		c.Reject(25, bundle(device), repeat(12, 64), ct)
		c.Reject(25, bundle(device), repeat(11, 64), ct[:len(ct)-1])
		if identity.VerifyLogin(want, c.OK(25, bundle(device), repeat(11, 64), corrupt(ct))) == nil {
			t.Fatal("implicit rejection failed")
		}
		init(c)
		other := exchange(t, c, cert, false, false)
		if bytes.Equal(binding, other) || identity.VerifyLogin(want, c.OK(25, bundle(device), repeat(11, 64), ct)) == nil {
			t.Fatal("login replay across connections")
		}
	})
	t.Run("RejectForgedCertificateVerify", func(t *testing.T) {
		c := launch(t, exe)
		init(c)
		peer := cert
		peer.PrivateKey = badHandshakeSigner{cert.PrivateKey.(crypto.Signer)}
		exchange(t, c, peer, true, false)
	})
	t.Run("RejectDiscovery", func(t *testing.T) {
		c := launch(t, exe)
		c.Reject(20, corrupt(pin), signing(1), root, d, m, scalar(7))
		c.Reject(20, pin, signing(1), root, corrupt(d), m, scalar(7))
		c.Reject(20, pin, signing(1), root, d, corrupt(m), scalar(7))
		c.Reject(20, pin, signing(1), root, d, m, scalar(8))
		other, _ := certificate(now, "fixture.test", 7, 2, false)
		c.Reject(20, pin, signing(1), other, d, m, scalar(7))
	})
	for _, tc := range []struct {
		name, host             string
		issuer, key            byte
		expired, alter, badsig bool
	}{
		{"WrongName", "other.test", 1, 2, false, false, false},
		{"WrongIssuer", "fixture.test", 7, 2, false, false, false},
		{"UndelegatedKey", "fixture.test", 1, 8, false, false, false},
		{"Expired", "fixture.test", 1, 2, true, false, false},
		{"ChangedRecord", "fixture.test", 1, 2, false, true, false},
		{"InvalidCertificateSignature", "fixture.test", 1, 2, false, false, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			c := launch(t, exe)
			init(c)
			_, peer := certificate(now, tc.host, tc.issuer, tc.key, tc.expired)
			if tc.badsig {
				peer.Certificate[0] = corrupt(peer.Certificate[0])
			}
			exchange(t, c, peer, true, tc.alter)
		})
	}
}
