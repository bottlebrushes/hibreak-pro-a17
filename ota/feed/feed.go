// Package feed defines the signed update manifest, and publishes and fetches releases.
package feed

import (
	"crypto/ed25519"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"

	"github.com/bottlebrushes/hibreak-pro-a17/ota/chunk"
	"github.com/klauspost/compress/zstd"
)

const (
	Device     = "bigme-hibreak-pro-b651"
	signDomain = "hbota-manifest-v1\n"
	maxSmall   = 64 << 20
)

type Hex [32]byte

func (h Hex) MarshalText() ([]byte, error) { return []byte(hex.EncodeToString(h[:])), nil }
func (h *Hex) UnmarshalText(b []byte) error {
	if hex.DecodedLen(len(b)) != len(h) {
		return errors.New("feed: want a SHA-256")
	}
	_, err := hex.Decode(h[:], b)
	return err
}
func (h Hex) String() string { return hex.EncodeToString(h[:]) }

type Image struct {
	Size   int64 `json:"size"`
	SHA256 Hex   `json:"sha256"`
	Index  Hex   `json:"index"`
}

type APK struct {
	Package     string `json:"package"`
	VersionCode int64  `json:"version_code"`
	VersionName string `json:"version_name"`
	Size        int64  `json:"size"`
	SHA256      Hex    `json:"sha256"`
}

type Manifest struct {
	Device    string    `json:"device"`
	Version   int64     `json:"version"` // increases with every release
	Name      string    `json:"name"`
	Commit    string    `json:"commit"`
	Changelog string    `json:"changelog"`
	Created   time.Time `json:"created"`
	System    *Image    `json:"system,omitempty"` // present for ROM releases
	APKs      []APK     `json:"apks,omitempty"`   // present for app releases
}

type envelope struct {
	Manifest  []byte `json:"manifest"`
	Signature []byte `json:"signature"`
}

func Seal(m *Manifest, key ed25519.PrivateKey) ([]byte, error) {
	if err := m.validate(); err != nil {
		return nil, err
	}
	b, err := json.Marshal(m)
	if err != nil {
		return nil, err
	}
	return json.Marshal(envelope{b, ed25519.Sign(key, append([]byte(signDomain), b...))})
}

func Unseal(b []byte, pub ed25519.PublicKey) (*Manifest, error) {
	var e envelope
	if err := json.Unmarshal(b, &e); err != nil {
		return nil, err
	}
	if len(pub) != ed25519.PublicKeySize || !ed25519.Verify(pub, append([]byte(signDomain), e.Manifest...), e.Signature) {
		return nil, errors.New("feed: manifest signature is not valid")
	}
	var m Manifest
	if err := json.Unmarshal(e.Manifest, &m); err != nil {
		return nil, err
	}
	return &m, m.validate()
}

func (m *Manifest) validate() error {
	switch {
	case m.Device != Device:
		return fmt.Errorf("feed: release is for %q", m.Device)
	case m.Version <= 0:
		return errors.New("feed: release has no version")
	case (m.System == nil) == (len(m.APKs) == 0):
		return errors.New("feed: a release holds either a system image or apps")
	case m.System != nil && (m.System.Size <= 0 || m.System.Size%chunk.Block != 0):
		return errors.New("feed: invalid system image size")
	}
	return nil
}

// Client reads a feed over HTTP(S). Everything it returns has been checked against the manifest signature
// or a hash that the manifest vouches for.
type Client struct {
	Base string
	Key  ed25519.PublicKey
	HTTP *http.Client
}

func (c *Client) do(path string, from, n int64) (io.ReadCloser, error) {
	req, err := http.NewRequest("GET", strings.TrimRight(c.Base, "/")+"/"+path, nil)
	if err != nil {
		return nil, err
	}
	want := http.StatusOK
	if n > 0 {
		req.Header.Set("Range", fmt.Sprintf("bytes=%d-%d", from, from+n-1))
		want = http.StatusPartialContent
	}
	resp, err := c.HTTP.Do(req)
	if err != nil {
		return nil, err
	}
	if resp.StatusCode != want {
		resp.Body.Close()
		return nil, fmt.Errorf("feed: %s: HTTP %s", path, resp.Status)
	}
	return resp.Body, nil
}

func (c *Client) small(path string) ([]byte, error) {
	r, err := c.do(path, 0, 0)
	if err != nil {
		return nil, err
	}
	defer r.Close()
	b, err := io.ReadAll(io.LimitReader(r, maxSmall+1))
	if err == nil && len(b) > maxSmall {
		err = fmt.Errorf("feed: %s is too large", path)
	}
	return b, err
}

func (c *Client) Latest() (*Manifest, error) {
	b, err := c.small("latest.json")
	if err != nil {
		return nil, err
	}
	return Unseal(b, c.Key)
}

func (c *Client) blob(h Hex) ([]byte, error) {
	b, err := c.small("blobs/" + h.String())
	if err != nil {
		return nil, err
	}
	if Hex(sum(b)) != h {
		return nil, fmt.Errorf("feed: %s is corrupt", h)
	}
	return b, nil
}

func (c *Client) Index(im *Image) (*chunk.Index, error) {
	b, err := c.blob(im.Index)
	if err != nil {
		return nil, err
	}
	x, err := chunk.Unmarshal(b)
	if err == nil && x.Size() != im.Size {
		err = errors.New("feed: index does not cover the image")
	}
	return x, err
}

func (c *Client) APK(a APK) ([]byte, error) { return c.blob(a.SHA256) }

const (
	maxGap  = 256 << 10
	maxSpan = 16 << 20
)

// Chunks downloads refs, which must be sorted by pack and offset, joining neighbours into single requests.
func (c *Client) Chunks(x *chunk.Index, refs []chunk.Ref, f func(chunk.Ref, []byte) error) error {
	dec, err := zstd.NewReader(nil, zstd.WithDecoderConcurrency(1))
	if err != nil {
		return err
	}
	defer dec.Close()
	var out []byte
	for i := 0; i < len(refs); {
		j, end := i+1, refs[i].Off+uint64(refs[i].CLen)
		for ; j < len(refs) && refs[j].Pack == refs[i].Pack && refs[j].Off-end <= maxGap &&
			refs[j].Off+uint64(refs[j].CLen)-refs[i].Off <= maxSpan; j++ {
			end = refs[j].Off + uint64(refs[j].CLen)
		}
		n := int64(end - refs[i].Off)
		span, err := c.span(x.Packs[refs[i].Pack], int64(refs[i].Off), n)
		if err != nil {
			return err
		}
		for _, r := range refs[i:j] {
			at := r.Off - refs[i].Off
			if out, err = dec.DecodeAll(span[at:at+uint64(r.CLen)], out[:0]); err != nil {
				return err
			}
			if len(out) != r.Len() || sum(out) != r.Hash {
				return errors.New("feed: downloaded chunk is corrupt")
			}
			if err := f(r, out); err != nil {
				return err
			}
		}
		i = j
	}
	return nil
}

func (c *Client) span(pack chunk.Hash, off, n int64) ([]byte, error) {
	var last error
	for try := 0; try < 4; try++ {
		time.Sleep(time.Duration(try*try) * time.Second)
		r, err := c.do("packs/"+Hex(pack).String(), off, n)
		if err != nil {
			last = err
			continue
		}
		b := make([]byte, n)
		_, err = io.ReadFull(r, b)
		r.Close()
		if err == nil {
			return b, nil
		}
		last = err
	}
	return nil, last
}
