// Package lp reads and writes Android logical-partition ("super") metadata, format 10.0-10.2.
// Layout and update order follow system/fs/fs_mgr/liblp, so an interrupted write always leaves
// a readable primary or backup copy.
package lp

import (
	"bytes"
	"crypto/sha256"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"sort"
	"strings"
)

const (
	Sector         = 512
	reserved       = 4096
	geometrySize   = 4096
	geometryMagic  = 0x616c4467
	headerMagic    = 0x414C5030
	geometryStruct = 52
	headerV10      = 128
	headerV12      = 256
	attrReadonly   = 1
	targetLinear   = 0
	blockSectors   = 8 // extents stay 4 KiB aligned
)

// Dev is the super block device, or an image file of it.
type Dev interface {
	io.ReaderAt
	io.WriterAt
	Sync() error
}

type geometry struct {
	Magic, StructSize uint32
	Checksum          [32]byte
	MaxSize           uint32
	SlotCount         uint32
	BlockSize         uint32
}

type table struct{ Offset, Num, EntrySize uint32 }

type header struct {
	Magic          uint32
	Major, Minor   uint16
	HeaderSize     uint32
	HeaderChecksum [32]byte
	TablesSize     uint32
	TablesChecksum [32]byte
	Partitions     table
	Extents        table
	Groups         table
	BlockDevices   table
}

type rawPartition struct {
	Name                          [36]byte
	Attr, FirstExtent, NumExtents uint32
	Group                         uint32
}

type rawExtent struct {
	Sectors uint64
	Type    uint32
	Data    uint64
	Source  uint32
}

type Group struct {
	Name  [36]byte
	Flags uint32
	Max   uint64
}

type BlockDevice struct {
	FirstSector     uint64
	Align, AlignOff uint32
	Size            uint64
	Name            [36]byte
	Flags           uint32
}

type Extent struct{ Start, Sectors uint64 }

type Partition struct {
	Name    string
	Attr    uint32
	Group   uint32
	Extents []Extent
}

func (p *Partition) Sectors() (n uint64) {
	for _, e := range p.Extents {
		n += e.Sectors
	}
	return n
}

type Metadata struct {
	geo        geometry
	hdr        header
	expanded   [headerV12 - headerV10]byte // flags and reserved bytes of a 1.2+ header, kept as read
	Partitions []Partition
	Groups     []Group
	Devices    []BlockDevice
}

func cstr(b []byte) string { return string(bytes.TrimRight(b, "\x00")) }

func readGeometry(d io.ReaderAt) (geometry, error) {
	var last error
	for _, off := range []int64{reserved, reserved + geometrySize} {
		b := make([]byte, geometryStruct)
		if _, err := d.ReadAt(b, off); err != nil {
			last = err
			continue
		}
		var g geometry
		if err := binary.Read(bytes.NewReader(b), binary.LittleEndian, &g); err != nil {
			return g, err
		}
		z := bytes.Clone(b)
		clear(z[8:40])
		if g.Magic != geometryMagic || g.StructSize != geometryStruct || sha256.Sum256(z) != g.Checksum ||
			g.SlotCount == 0 || g.MaxSize%Sector != 0 {
			last = errors.New("lp: invalid geometry")
			continue
		}
		return g, nil
	}
	return geometry{}, last
}

func (g geometry) offset(slot int, backup bool) int64 {
	n := int64(slot)
	if backup {
		n += int64(g.SlotCount)
	}
	return reserved + 2*geometrySize + n*int64(g.MaxSize)
}

func readCopy(d io.ReaderAt, g geometry, slot int, backup bool) ([]byte, *Metadata, error) {
	buf := make([]byte, g.MaxSize)
	if _, err := d.ReadAt(buf, g.offset(slot, backup)); err != nil {
		return nil, nil, err
	}
	m := &Metadata{geo: g}
	h := &m.hdr
	if err := binary.Read(bytes.NewReader(buf), binary.LittleEndian, h); err != nil {
		return nil, nil, err
	}
	want := uint32(headerV10)
	if h.Minor >= 2 {
		want = headerV12
	}
	if h.Magic != headerMagic || h.Major != 10 || h.Minor > 2 || h.HeaderSize != want ||
		uint64(h.HeaderSize)+uint64(h.TablesSize) > uint64(len(buf)) {
		return nil, nil, errors.New("lp: invalid header")
	}
	hb := bytes.Clone(buf[:h.HeaderSize])
	clear(hb[12:44])
	if sha256.Sum256(hb) != h.HeaderChecksum {
		return nil, nil, errors.New("lp: header checksum mismatch")
	}
	if want == headerV12 {
		copy(m.expanded[:], buf[headerV10:headerV12])
	}
	tb := buf[h.HeaderSize : h.HeaderSize+h.TablesSize]
	if sha256.Sum256(tb) != h.TablesChecksum {
		return nil, nil, errors.New("lp: tables checksum mismatch")
	}
	var parts []rawPartition
	var exts []rawExtent
	if err := errors.Join(readTable(tb, h.Partitions, &parts), readTable(tb, h.Extents, &exts),
		readTable(tb, h.Groups, &m.Groups), readTable(tb, h.BlockDevices, &m.Devices)); err != nil {
		return nil, nil, err
	}
	if len(m.Devices) != 1 {
		return nil, nil, fmt.Errorf("lp: %d block devices, want 1", len(m.Devices))
	}
	for _, r := range parts {
		p := Partition{Name: cstr(r.Name[:]), Attr: r.Attr, Group: r.Group}
		if uint64(r.FirstExtent)+uint64(r.NumExtents) > uint64(len(exts)) || int(r.Group) >= len(m.Groups) {
			return nil, nil, fmt.Errorf("lp: partition %s is out of range", p.Name)
		}
		for _, e := range exts[r.FirstExtent : r.FirstExtent+r.NumExtents] {
			if e.Type != targetLinear || e.Source != 0 {
				return nil, nil, fmt.Errorf("lp: partition %s has an unsupported extent", p.Name)
			}
			p.Extents = append(p.Extents, Extent{e.Data, e.Sectors})
		}
		m.Partitions = append(m.Partitions, p)
	}
	if err := m.validate(); err != nil {
		return nil, nil, err
	}
	return buf[:h.HeaderSize+h.TablesSize], m, nil
}

func readTable[T any](tb []byte, t table, out *[]T) error {
	var zero T
	n := uint64(t.Num) * uint64(t.EntrySize)
	if int(t.EntrySize) != binary.Size(zero) || uint64(t.Offset)+n > uint64(len(tb)) {
		return errors.New("lp: invalid table descriptor")
	}
	*out = make([]T, t.Num)
	return binary.Read(bytes.NewReader(tb[t.Offset:uint64(t.Offset)+n]), binary.LittleEndian, *out)
}

// Read returns the metadata Android would use for a slot: the primary copy, or the backup if it is damaged.
func Read(d io.ReaderAt, slot int) (*Metadata, error) {
	g, err := readGeometry(d)
	if err != nil {
		return nil, err
	}
	if slot < 0 || slot >= int(g.SlotCount) {
		return nil, fmt.Errorf("lp: slot %d out of range", slot)
	}
	_, m, err := readCopy(d, g, slot, false)
	if err == nil {
		return m, nil
	}
	_, m, berr := readCopy(d, g, slot, true)
	if berr != nil {
		return nil, fmt.Errorf("primary: %w; backup: %w", err, berr)
	}
	return m, nil
}

func (m *Metadata) SlotCount() int { return int(m.geo.SlotCount) }

func (m *Metadata) Find(name string) *Partition {
	for i := range m.Partitions {
		if m.Partitions[i].Name == name {
			return &m.Partitions[i]
		}
	}
	return nil
}

// validate rejects out-of-range or overlapping extents.
func (m *Metadata) validate() error {
	dev := m.Devices[0]
	var all []Extent
	for _, p := range m.Partitions {
		for _, e := range p.Extents {
			end := e.Start + e.Sectors
			if e.Sectors == 0 || end < e.Start || e.Start < dev.FirstSector || end > dev.Size/Sector {
				return fmt.Errorf("lp: %s has an extent outside super", p.Name)
			}
			all = append(all, e)
		}
	}
	sort.Slice(all, func(i, j int) bool { return all[i].Start < all[j].Start })
	for i := 1; i < len(all); i++ {
		if all[i-1].Start+all[i-1].Sectors > all[i].Start {
			return fmt.Errorf("lp: extents overlap at sector %d", all[i].Start)
		}
	}
	return nil
}

func (m *Metadata) free() []Extent {
	var used []Extent
	for _, p := range m.Partitions {
		used = append(used, p.Extents...)
	}
	sort.Slice(used, func(i, j int) bool { return used[i].Start < used[j].Start })
	align := func(s uint64) uint64 { return (s + blockSectors - 1) / blockSectors * blockSectors }
	var out []Extent
	at := align(m.Devices[0].FirstSector)
	for _, e := range append(used, Extent{Start: m.Devices[0].Size / Sector}) {
		if e.Start > at {
			if n := (e.Start - at) / blockSectors * blockSectors; n > 0 {
				out = append(out, Extent{at, n})
			}
		}
		at = max(at, align(e.Start+e.Sectors))
	}
	return out
}

func (m *Metadata) FreeSectors() (n uint64) {
	for _, e := range m.free() {
		n += e.Sectors
	}
	return n
}

// Resize grows or shrinks a partition. Existing data keeps its place; new space comes from free gaps, largest first.
func (m *Metadata) Resize(name string, sectors uint64) error {
	p := m.Find(name)
	if p == nil {
		return fmt.Errorf("lp: no partition %s", name)
	}
	if sectors%blockSectors != 0 {
		return fmt.Errorf("lp: size %d is not 4 KiB aligned", sectors)
	}
	have := p.Sectors()
	if sectors <= have {
		var kept []Extent
		for left, i := sectors, 0; left > 0; i++ {
			e := p.Extents[i]
			e.Sectors = min(e.Sectors, left)
			left -= e.Sectors
			kept = append(kept, e)
		}
		p.Extents = kept
		return nil
	}
	need := sectors - have
	gaps := m.free()
	sort.SliceStable(gaps, func(i, j int) bool { return gaps[i].Sectors > gaps[j].Sectors })
	added := append([]Extent(nil), p.Extents...)
	for _, g := range gaps {
		if need == 0 {
			break
		}
		g.Sectors = min(g.Sectors, need)
		need -= g.Sectors
		if n := len(added); n > 0 && added[n-1].Start+added[n-1].Sectors == g.Start {
			added[n-1].Sectors += g.Sectors
		} else {
			added = append(added, g)
		}
	}
	if need > 0 {
		return fmt.Errorf("lp: %s needs %d more sectors than super has free", name, need)
	}
	p.Extents = added
	p.Attr |= attrReadonly
	return nil
}

func (m *Metadata) serialize() ([]byte, error) {
	if err := m.validate(); err != nil {
		return nil, err
	}
	var parts []rawPartition
	var exts []rawExtent
	for _, p := range m.Partitions {
		r := rawPartition{Attr: p.Attr, FirstExtent: uint32(len(exts)), NumExtents: uint32(len(p.Extents)), Group: p.Group}
		if len(p.Name) > len(r.Name) {
			return nil, fmt.Errorf("lp: name %q is too long", p.Name)
		}
		copy(r.Name[:], p.Name)
		for _, e := range p.Extents {
			exts = append(exts, rawExtent{Sectors: e.Sectors, Data: e.Start})
		}
		parts = append(parts, r)
	}
	var tb bytes.Buffer
	put := func(n int, size int, v any) table {
		t := table{uint32(tb.Len()), uint32(n), uint32(size)}
		binary.Write(&tb, binary.LittleEndian, v) // bytes.Buffer writes of fixed-size values cannot fail
		return t
	}
	h := m.hdr
	h.Partitions = put(len(parts), binary.Size(rawPartition{}), parts)
	h.Extents = put(len(exts), binary.Size(rawExtent{}), exts)
	h.Groups = put(len(m.Groups), binary.Size(Group{}), m.Groups)
	h.BlockDevices = put(len(m.Devices), binary.Size(BlockDevice{}), m.Devices)
	h.TablesSize = uint32(tb.Len())
	h.TablesChecksum = sha256.Sum256(tb.Bytes())
	h.HeaderChecksum = [32]byte{}
	var hb bytes.Buffer
	binary.Write(&hb, binary.LittleEndian, h)
	if h.HeaderSize == headerV12 {
		hb.Write(m.expanded[:])
	}
	sum := sha256.Sum256(hb.Bytes())
	out := append(hb.Bytes(), tb.Bytes()...)
	copy(out[12:44], sum[:])
	if len(out) > int(m.geo.MaxSize) {
		return nil, errors.New("lp: metadata is too large")
	}
	return out, nil
}

// Write replaces one slot's metadata. Both copies are first made to agree on the old contents, then the
// primary and the backup are replaced in turn, each synced before the next, so one valid copy always exists.
func (m *Metadata) Write(d Dev, slot int) error {
	blob, err := m.serialize()
	if err != nil {
		return err
	}
	g, err := readGeometry(d)
	if err != nil {
		return err
	}
	if g != m.geo {
		return errors.New("lp: geometry changed since it was read")
	}
	put := func(b []byte, backup bool) error {
		pad := make([]byte, (len(b)+4095)/4096*4096)
		copy(pad, b)
		if _, err := d.WriteAt(pad, g.offset(slot, backup)); err != nil {
			return err
		}
		return d.Sync()
	}
	oldP, _, errP := readCopy(d, g, slot, false)
	oldB, _, errB := readCopy(d, g, slot, true)
	switch {
	case errP != nil && errB != nil:
		return fmt.Errorf("lp: slot %d has no valid copy: %w", slot, errP)
	case errP != nil:
		err = put(oldB, false)
	case errB != nil || !bytes.Equal(oldP, oldB):
		err = put(oldP, true)
	}
	if err != nil {
		return err
	}
	if err := put(blob, false); err != nil {
		return err
	}
	return put(blob, true)
}

// View exposes a partition's contents as one contiguous range.
type View struct {
	d    Dev
	ext  []Extent
	size int64
}

func (m *Metadata) Open(d Dev, name string) (*View, error) {
	p := m.Find(name)
	if p == nil || len(p.Extents) == 0 {
		return nil, fmt.Errorf("lp: partition %s is empty or missing", name)
	}
	return &View{d, p.Extents, int64(p.Sectors()) * Sector}, nil
}

func (v *View) Size() int64 { return v.size }
func (v *View) Sync() error { return v.d.Sync() }

func (v *View) each(b []byte, off int64, f func([]byte, int64) (int, error)) (n int, err error) {
	if off < 0 || off+int64(len(b)) > v.size {
		return 0, fmt.Errorf("lp: range %d+%d is outside the partition", off, len(b))
	}
	for _, e := range v.ext {
		if len(b) == 0 {
			break
		}
		l := int64(e.Sectors) * Sector
		if off >= l {
			off -= l
			continue
		}
		c := b[:min(int64(len(b)), l-off)]
		k, err := f(c, int64(e.Start)*Sector+off)
		n += k
		if err != nil {
			return n, err
		}
		b, off = b[len(c):], 0
	}
	return n, nil
}

func (v *View) ReadAt(b []byte, off int64) (int, error)  { return v.each(b, off, v.d.ReadAt) }
func (v *View) WriteAt(b []byte, off int64) (int, error) { return v.each(b, off, v.d.WriteAt) }

func (m *Metadata) String() string {
	var s strings.Builder
	for _, p := range m.Partitions {
		fmt.Fprintf(&s, "%-14s %9d sectors %v\n", p.Name, p.Sectors(), p.Extents)
	}
	fmt.Fprintf(&s, "free %d sectors\n", m.FreeSectors())
	return s.String()
}
