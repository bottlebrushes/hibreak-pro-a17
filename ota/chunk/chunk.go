// Package chunk splits system images into content-defined, 4 KiB aligned chunks. Files that move inside
// a rebuilt ext4 image keep their chunks, so an update only downloads what really changed.
package chunk

import (
	"bufio"
	"bytes"
	"crypto/sha256"
	"encoding/binary"
	"errors"
	"fmt"
	"hash/crc32"
	"io"
)

const (
	Block     = 4096
	minBlocks = 4
	maxBlocks = 64
	cutMask   = 15 // average 16 blocks after the minimum
)

var castagnoli = crc32.MakeTable(crc32.Castagnoli)

type Hash = [sha256.Size]byte

// Split calls f for each chunk in order. The slice is only valid during the call.
func Split(r io.Reader, f func(off int64, data []byte) error) error {
	br := bufio.NewReaderSize(r, 4<<20)
	buf := make([]byte, 0, maxBlocks*Block)
	var off int64
	flush := func() error {
		if len(buf) == 0 {
			return nil
		}
		err := f(off, buf)
		off += int64(len(buf))
		buf = buf[:0]
		return err
	}
	for {
		n := len(buf)
		buf = buf[:n+Block]
		_, err := io.ReadFull(br, buf[n:])
		if err == io.EOF {
			buf = buf[:n]
			return flush()
		}
		if err != nil {
			return fmt.Errorf("image is not a whole number of 4 KiB blocks: %w", err)
		}
		k := len(buf) / Block
		if k == maxBlocks || k >= minBlocks && crc32.Checksum(buf[n:], castagnoli)&cutMask == 0 {
			if err := flush(); err != nil {
				return err
			}
		}
	}
}

// Ref locates one chunk of an image inside the pack files of a feed.
type Ref struct {
	Hash   Hash
	Blocks uint32
	Pack   uint32 // index into Index.Packs
	Off    uint64 // of the zstd frame inside the pack
	CLen   uint32
}

func (r Ref) Len() int { return int(r.Blocks) * Block }

type Index struct {
	Packs []Hash // each pack file is named after its SHA-256
	Refs  []Ref
}

var magic = [8]byte{'H', 'B', 'I', 'D', 'X', '0', '0', '1'}

func (x *Index) Marshal() []byte {
	var b bytes.Buffer
	b.Write(magic[:])
	binary.Write(&b, binary.LittleEndian, [2]uint32{uint32(len(x.Packs)), uint32(len(x.Refs))})
	binary.Write(&b, binary.LittleEndian, x.Packs)
	binary.Write(&b, binary.LittleEndian, x.Refs)
	return b.Bytes()
}

// IsIndex reports whether a file starting with b is an index.
func IsIndex(b []byte) bool { return bytes.HasPrefix(b, magic[:]) }

func Unmarshal(b []byte) (*Index, error) {
	bad := errors.New("chunk: malformed index")
	if len(b) < 16 || !bytes.Equal(b[:8], magic[:]) {
		return nil, bad
	}
	np, nr := binary.LittleEndian.Uint32(b[8:]), binary.LittleEndian.Uint32(b[12:])
	if uint64(len(b)) != 16+uint64(np)*32+uint64(nr)*uint64(binary.Size(Ref{})) {
		return nil, bad
	}
	x := &Index{Packs: make([]Hash, np), Refs: make([]Ref, nr)}
	r := bytes.NewReader(b[16:])
	if err := errors.Join(binary.Read(r, binary.LittleEndian, x.Packs), binary.Read(r, binary.LittleEndian, x.Refs)); err != nil {
		return nil, err
	}
	for _, c := range x.Refs {
		if c.Pack >= np || c.Blocks == 0 || c.Blocks > maxBlocks {
			return nil, bad
		}
	}
	return x, nil
}

func (x *Index) Size() (n int64) {
	for _, c := range x.Refs {
		n += int64(c.Len())
	}
	return n
}
