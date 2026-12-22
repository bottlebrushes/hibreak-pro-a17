package feed

import (
	"bytes"
	"crypto/ed25519"
	"math/rand"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"sort"
	"testing"
	"time"

	"github.com/bottlebrushes/hibreak-pro-a17/ota/chunk"
)

func newFeed(t *testing.T) (Dir, ed25519.PrivateKey, *Client) {
	t.Helper()
	pub, key, _ := ed25519.GenerateKey(nil)
	d := Dir(t.TempDir())
	srv := httptest.NewServer(http.FileServer(http.Dir(string(d))))
	t.Cleanup(srv.Close)
	return d, key, &Client{Base: srv.URL, Key: pub, HTTP: srv.Client()}
}

func publish(t *testing.T, d Dir, key ed25519.PrivateKey, version int64, img []byte) AddStats {
	t.Helper()
	p := filepath.Join(t.TempDir(), "system.img")
	if err := os.WriteFile(p, img, 0o600); err != nil {
		t.Fatal(err)
	}
	im, st, err := d.AddImage(p)
	if err != nil {
		t.Fatal(err)
	}
	if err := d.Release(&Manifest{Device: Device, Version: version, Name: "n", Created: time.Now(), System: im}, key); err != nil {
		t.Fatal(err)
	}
	return st
}

func download(c *Client) ([]byte, error) {
	m, err := c.Latest()
	if err != nil {
		return nil, err
	}
	x, err := c.Index(m.System)
	if err != nil {
		return nil, err
	}
	refs := append([]chunk.Ref(nil), x.Refs...)
	sort.Slice(refs, func(i, j int) bool {
		return refs[i].Pack < refs[j].Pack || refs[i].Pack == refs[j].Pack && refs[i].Off < refs[j].Off
	})
	got := map[chunk.Hash][]byte{}
	if err := c.Chunks(x, refs, func(r chunk.Ref, b []byte) error { got[r.Hash] = bytes.Clone(b); return nil }); err != nil {
		return nil, err
	}
	var out []byte
	for _, r := range x.Refs {
		out = append(out, got[r.Hash]...)
	}
	return out, nil
}

func image(seed int64, blocks int) []byte {
	b := make([]byte, blocks*chunk.Block)
	rand.New(rand.NewSource(seed)).Read(b)
	clear(b[10*chunk.Block : 200*chunk.Block]) // repeated chunks
	return b
}

func TestSecondReleaseOnlyAddsWhatChanged(t *testing.T) {
	d, key, c := newFeed(t)
	one := image(1, 4000)
	publish(t, d, key, 1, one)
	two := append(image(2, 300)[:5*chunk.Block], one...) // everything moved by five blocks
	st := publish(t, d, key, 2, two)
	if st.NewChunks > 10 {
		t.Fatalf("%d of %d chunks were added again", st.NewChunks, st.Chunks)
	}
	got, err := download(c)
	if err != nil || !bytes.Equal(got, two) {
		t.Fatalf("download differs: %v", err)
	}
}

func TestRejectsWhatTheKeyDidNotSign(t *testing.T) {
	d, key, c := newFeed(t)
	publish(t, d, key, 1, image(1, 500))
	first, err := os.ReadFile(filepath.Join(string(d), "latest.json"))
	if err != nil {
		t.Fatal(err)
	}
	_, other, _ := ed25519.GenerateKey(nil)
	m, _ := c.Latest()
	forged, _ := Seal(m, other)
	flipped := bytes.Clone(first)
	flipped[20] ^= 1
	for name, b := range map[string][]byte{"another key": forged, "changed manifest": flipped} {
		os.WriteFile(filepath.Join(string(d), "latest.json"), b, 0o644)
		if _, err := c.Latest(); err == nil {
			t.Errorf("accepted %s", name)
		}
	}
	os.WriteFile(filepath.Join(string(d), "latest.json"), first, 0o644)
	if err := d.Release(m, key); err == nil {
		t.Error("published the same version twice")
	}
	for _, dir := range []string{"packs", "blobs"} {
		files, _ := filepath.Glob(filepath.Join(string(d), dir, "*"))
		b, _ := os.ReadFile(files[0])
		bad := bytes.Clone(b)
		bad[len(bad)/2] ^= 1
		os.WriteFile(files[0], bad, 0o644)
		if _, err := download(c); err == nil {
			t.Errorf("accepted damage in %s", dir)
		}
		os.WriteFile(files[0], b, 0o644)
	}
	if _, err := download(c); err != nil {
		t.Fatal(err)
	}
}
