package api

// laobing-homeip fork patch (v0.3.8): TLS fingerprint camouflage for the
// HTTP/2 MASQUE dial. Field evidence (2026-12-22, user home Wi-Fi): the
// official 1.1.1.1 app connects instantly on the same network while stock
// usque H2 gets TCP RST on 16/18 endpoints -- the ISP DPI resets Go's
// stock ClientHello (JA3) but passes the official client's. uTLS parrots
// a Chrome ClientHello instead; optional first-write fragmentation splits
// the ClientHello across TCP segments so SNI-based middleboxes that do
// not reassemble streams never see the full hello in one packet.
// H3/QUIC is untouched (quic-go owns its TLS stack; no uTLS hook there).

import (
	"context"
	"crypto/tls"
	"fmt"
	"log"
	"net"
	"time"

	utls "github.com/refraction-networking/utls"
)

// Fingerprint selects the ClientHello parrot for HTTP/2 dials:
// "" (stock Go) or "chrome" (uTLS HelloChrome_Auto). Set from --fingerprint.
var Fingerprint string

// TLSFragment splits the first TLS write (ClientHello) into small TCP
// segments. Set from --tls-fragment.
var TLSFragment bool

// dialTLSFingerprint performs the TLS handshake over conn using the
// configured fingerprint, preserving mTLS client cert, SNI and the
// endpoint public-key pinning callback from tlsConfig.
func dialTLSFingerprint(ctx context.Context, conn net.Conn, tlsConfig *tls.Config) (net.Conn, tls.ConnectionState, error) {
	if TLSFragment {
		conn = &fragmentConn{Conn: conn}
	}
	if Fingerprint != "chrome" {
		tlsConn := tls.Client(conn, tlsConfig)
		if err := tlsConn.HandshakeContext(ctx); err != nil {
			return nil, tls.ConnectionState{}, err
		}
		return tlsConn, tlsConn.ConnectionState(), nil
	}
	ucfg := &utls.Config{
		ServerName:         tlsConfig.ServerName,
		InsecureSkipVerify: true, // pinning callback below does the real check, as in PrepareTlsConfig
		VerifyPeerCertificate: tlsConfig.VerifyPeerCertificate,
		NextProtos:            []string{"h2", "http/1.1"},
	}
	for _, c := range tlsConfig.Certificates {
		ucfg.Certificates = append(ucfg.Certificates, utls.Certificate{
			Certificate: c.Certificate,
			PrivateKey:  c.PrivateKey,
		})
	}
	uconn := utls.UClient(conn, ucfg, utls.HelloChrome_Auto)
	if err := uconn.HandshakeContext(ctx); err != nil {
		return nil, tls.ConnectionState{}, fmt.Errorf("utls chrome handshake: %w", err)
	}
	st := uconn.ConnectionState()
	log.Printf("HTTP/2: uTLS Chrome fingerprint handshake ok, ALPN=%s", st.NegotiatedProtocol)
	return uconn, st, nil
}

// fragmentConn splits the first Write into small chunks (ClientHello
// fragmentation). Later writes pass through untouched.
type fragmentConn struct {
	net.Conn
	done bool
}

func (c *fragmentConn) Write(b []byte) (int, error) {
	if c.done || len(b) < 100 {
		c.done = true
		return c.Conn.Write(b)
	}
	c.done = true
	if tc, ok := c.Conn.(*net.TCPConn); ok {
		_ = tc.SetNoDelay(true)
	}
	total := 0
	// First chunk tiny (record header + start of hello), then 64B pieces:
	// no single segment contains the full SNI.
	sizes := []int{5, 32, 64}
	i := 0
	for total < len(b) {
		n := 64
		if i < len(sizes) {
			n = sizes[i]
		}
		i++
		if total+n > len(b) {
			n = len(b) - total
		}
		w, err := c.Conn.Write(b[total : total+n])
		total += w
		if err != nil {
			return total, err
		}
		time.Sleep(2 * time.Millisecond)
	}
	return total, nil
}
