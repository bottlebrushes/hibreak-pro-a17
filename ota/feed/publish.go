package feed

import (
	"bufio"
	"crypto/ed25519"
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"

	"github.com/bottlebrushes/hibreak-pro-a17/ota/chunk"
	"github.com/klauspost/compress/zstd"
)

func sum(b []byte) [32]byte { return sha256.Sum256(b) }

// Dir is a feed on disk, served as static files:
//
//	latest.json       signed manifest of the newest release
//	releases/N.json   signed manifest of release N
//	blobs/SHA256      chunk indexes and APKs
//	packs/SHA256      zstd chunks added by one release
type Dir string

func (d Dir) put(name string, b []byte) error {
	p := filepath.Join(string(d), name)
	if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
		return err
	}
	f, err := os.CreateTemp(filepath.Dir(p), ".tmp-*")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	_, err = f.Write(b)
	if err = errors.Join(err, f.Chmod(0o644), f.Sync(), f.Close()); err != nil {
		return err
	}
	return os.Rename(f.Name(), p)
}

// Current returns the newest release, or nil for an empty feed.
func (d Dir) Current(pub ed25519.PublicKey) (*Manifest, error) {
	b, err := os.ReadFile(filepath.Join(string(d), "latest.json"))
	if errors.Is(err, fs.ErrNotExist) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	return Unseal(b, pub)
}

// Release signs m and makes it the newest release. Its version must be higher than the current one.
func (d Dir) Release(m *Manifest, key ed25519.PrivateKey) error {
	cur, err := d.Current(key.Public().(ed25519.PublicKey))
	if err != nil {
		return err
	}
	if cur != nil && m.Version <= cur.Version {
		return fmt.Errorf("feed: version %d is not newer than %d", m.Version, cur.Version)
	}
	b, err := Seal(m, key)
	if err != nil {
		return err
	}
	if err := d.put(fmt.Sprintf("releases/%d.json", m.Version), b); err != nil {
		return err
	}
	return d.put("latest.json", b)
}

func (d Dir) AddAPK(path string) (Hex, int64, error) {
	b, err := os.ReadFile(path)
	if err != nil {
		return Hex{}, 0, err
	}
	h := Hex(sum(b))
	return h, int64(len(b)), d.put("blobs/"+h.String(), b)
}

type AddStats struct{ Chunks, NewChunks, Downloaded int64 }

// AddImage stores the chunks of an image that no earlier release has.
func (d Dir) AddImage(path string) (*Image, AddStats, error) {
	var st AddStats
	known, err := d.known()
	if err != nil {
		return nil, st, err
	}
	in, err := os.Open(path)
	if err != nil {
		return nil, st, err
	}
	defer in.Close()
	if err := os.MkdirAll(filepath.Join(string(d), "packs"), 0o755); err != nil {
		return nil, st, err
	}
	tmp, err := os.CreateTemp(filepath.Join(string(d), "packs"), ".tmp-*")
	if err != nil {
		return nil, st, err
	}
	defer os.Remove(tmp.Name())
	defer tmp.Close()
	packSum, imgSum := sha256.New(), sha256.New()
	w := bufio.NewWriterSize(io.MultiWriter(tmp, packSum), 4<<20)
	enc, err := zstd.NewWriter(nil, zstd.WithEncoderLevel(zstd.SpeedBetterCompression), zstd.WithEncoderCRC(false))
	if err != nil {
		return nil, st, err
	}
	type loc struct {
		pack chunk.Hash // zero for the pack being written
		ref  chunk.Ref
	}
	var order []loc
	fresh := map[chunk.Hash]chunk.Ref{}
	var off uint64
	var size int64
	err = chunk.Split(io.TeeReader(in, imgSum), func(_ int64, b []byte) error {
		h := sum(b)
		size += int64(len(b))
		if k, ok := known[h]; ok {
			order = append(order, loc{k.pack, k.ref})
			return nil
		}
		r, ok := fresh[h]
		if !ok {
			z := enc.EncodeAll(b, nil)
			r = chunk.Ref{Hash: h, Blocks: uint32(len(b) / chunk.Block), Off: off, CLen: uint32(len(z))}
			if _, err := w.Write(z); err != nil {
				return err
			}
			off += uint64(len(z))
			fresh[h] = r
		}
		order = append(order, loc{ref: r})
		return nil
	})
	if err != nil {
		return nil, st, err
	}
	if err := errors.Join(w.Flush(), tmp.Chmod(0o644), tmp.Sync()); err != nil {
		return nil, st, err
	}
	pack := chunk.Hash(packSum.Sum(nil))
	if len(fresh) > 0 {
		if err := os.Rename(tmp.Name(), filepath.Join(string(d), "packs", Hex(pack).String())); err != nil {
			return nil, st, err
		}
	}
	x := &chunk.Index{}
	ids := map[chunk.Hash]uint32{}
	for _, l := range order {
		p := l.pack
		if p == (chunk.Hash{}) {
			p = pack
		}
		id, ok := ids[p]
		if !ok {
			id = uint32(len(x.Packs))
			ids[p] = id
			x.Packs = append(x.Packs, p)
		}
		l.ref.Pack = id
		x.Refs = append(x.Refs, l.ref)
	}
	b := x.Marshal()
	im := &Image{Size: size, SHA256: Hex(imgSum.Sum(nil)), Index: Hex(sum(b))}
	st = AddStats{int64(len(order)), int64(len(fresh)), int64(off)}
	return im, st, d.put("blobs/"+im.Index.String(), b)
}

type knownRef struct {
	pack chunk.Hash
	ref  chunk.Ref
}

// known lists every chunk of the released images.
func (d Dir) known() (map[chunk.Hash]knownRef, error) {
	out := map[chunk.Hash]knownRef{}
	names, err := filepath.Glob(filepath.Join(string(d), "blobs", "*"))
	if err != nil {
		return nil, err
	}
	for _, n := range names {
		f, err := os.Open(n)
		if err != nil {
			return nil, err
		}
		b := make([]byte, 8)
		_, err = io.ReadFull(f, b)
		f.Close()
		if err != nil || !chunk.IsIndex(b) {
			continue // an APK
		}
		if b, err = os.ReadFile(n); err != nil {
			return nil, err
		}
		x, err := chunk.Unmarshal(b)
		if err != nil {
			return nil, fmt.Errorf("%s: %w", n, err)
		}
		for _, r := range x.Refs {
			out[r.Hash] = knownRef{x.Packs[r.Pack], r}
		}
	}
	return out, nil
}
