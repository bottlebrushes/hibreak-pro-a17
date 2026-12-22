package engine

import (
	"bytes"
	"compress/gzip"
	"crypto/sha256"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"math/rand"
	"os"
	"testing"

	"github.com/bottlebrushes/hibreak-pro-a17/ota/chunk"
	"github.com/bottlebrushes/hibreak-pro-a17/ota/feed"
	"github.com/bottlebrushes/hibreak-pro-a17/ota/lp"
)

var errPower = errors.New("power lost")

// power counts writes and cuts the power at one of them.
type power struct {
	left int // writes until the cut; negative means never
	ops  int
	off  bool
	rng  *rand.Rand
}

func (p *power) spend() error {
	if p.off {
		return errPower
	}
	p.ops++
	if p.left == 0 {
		p.off = true
		return errPower
	}
	p.left--
	return nil
}

const sec = 512

// disk loses a random part of everything written since the last Sync when the power goes.
type disk struct {
	p       *power
	now     []byte
	durable []byte
	dirty   map[int64]bool
}

func newDisk(p *power, b []byte) *disk {
	return &disk{p, bytes.Clone(b), bytes.Clone(b), map[int64]bool{}}
}
func (d *disk) Size() int64  { return int64(len(d.now)) }
func (d *disk) Close() error { return nil }
func (d *disk) ReadAt(b []byte, off int64) (int, error) {
	if d.p.off {
		return 0, errPower
	}
	n := copy(b, d.now[off:])
	if n < len(b) {
		return n, io.EOF
	}
	return n, nil
}
func (d *disk) WriteAt(b []byte, off int64) (int, error) {
	if off%sec != 0 || len(b)%sec != 0 || off+int64(len(b)) > int64(len(d.now)) {
		return 0, fmt.Errorf("bad write %d+%d", off, len(b))
	}
	err := d.p.spend()
	copy(d.now[off:], b) // on a cut this write is in flight, and crash() decides what lands
	for s := off / sec; s < (off+int64(len(b)))/sec; s++ {
		d.dirty[s] = true
	}
	return len(b), err
}
func (d *disk) Sync() error {
	if err := d.p.spend(); err != nil {
		return err
	}
	for s := range d.dirty {
		copy(d.durable[s*sec:(s+1)*sec], d.now[s*sec:])
	}
	clear(d.dirty)
	return nil
}
func (d *disk) crash() {
	keep := d.p.rng.Float64()
	for s := range d.dirty {
		if d.p.rng.Float64() < keep {
			copy(d.durable[s*sec:(s+1)*sec], d.now[s*sec:])
		}
	}
	copy(d.now, d.durable)
	clear(d.dirty)
}

type slotState struct {
	prio, tries int
	ok          bool
}

// phone models the bootloader's slot table and the state file.
type phone struct {
	p     *power
	cur   int
	slots [2]slotState
	state State
	super *disk
	parts map[string]*disk
}

func (f *phone) Current() (int, error) { return f.cur, nil }
func (f *phone) Active() (int, error) {
	if f.slots[1].prio > f.slots[0].prio {
		return 1, nil
	}
	return 0, nil
}
func (f *phone) SetActive(s int) error {
	if err := f.p.spend(); err != nil {
		return err
	}
	f.slots[s] = slotState{prio: 15, tries: 7}
	f.slots[1-s].prio = min(f.slots[1-s].prio, 14)
	return nil
}
func (f *phone) SetUnbootable(s int) error {
	if err := f.p.spend(); err != nil {
		return err
	}
	f.slots[s] = slotState{}
	return nil
}
func (f *phone) MarkSuccessful() error {
	if err := f.p.spend(); err != nil {
		return err
	}
	f.slots[f.cur].ok, f.slots[f.cur].tries = true, 1
	return nil
}
func (f *phone) Load() (State, error) { return f.state, nil }
func (f *phone) Save(s State) error {
	if err := f.p.spend(); err != nil {
		return err
	}
	f.state = s
	return nil
}

func (f *phone) powerOn(left int) {
	for _, d := range f.parts {
		d.crash()
	}
	f.super.crash()
	f.p.off, f.p.left = false, left
}

// boot picks a slot the way the bootloader does. starts says whether a slot's Android gets as far as Guard.
func (f *phone) boot(t *testing.T, starts func(slot int) bool) {
	t.Helper()
	for range 20 {
		s, _ := f.Active()
		if f.slots[s].prio == 0 || !f.slots[s].ok && f.slots[s].tries == 0 {
			f.slots[s] = slotState{}
			if s, _ = f.Active(); f.slots[s].prio == 0 {
				t.Fatal("BRICK: no bootable slot")
			}
			continue
		}
		if !f.slots[s].ok {
			f.slots[s].tries--
		}
		if starts(s) {
			f.cur = s
			return
		}
	}
	t.Fatal("BRICK: boot loop")
}

type memSource struct {
	x    *chunk.Index
	data map[chunk.Hash][]byte
}

func (m memSource) Chunks(_ *chunk.Index, refs []chunk.Ref, f func(chunk.Ref, []byte) error) error {
	for _, r := range refs {
		if err := f(r, m.data[r.Hash]); err != nil {
			return err
		}
	}
	return nil
}

func release(t *testing.T, version int64, img []byte) (Release, memSource) {
	t.Helper()
	x := &chunk.Index{Packs: make([]chunk.Hash, 1)}
	src := memSource{x, map[chunk.Hash][]byte{}}
	if err := chunk.Split(bytes.NewReader(img), func(_ int64, b []byte) error {
		h := chunk.Hash(sha256.Sum256(b))
		src.data[h] = bytes.Clone(b)
		x.Refs = append(x.Refs, chunk.Ref{Hash: h, Blocks: uint32(len(b) / chunk.Block)})
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	return Release{Version: version, Name: fmt.Sprint("v", version), Index: x, DropStock: true,
		Image: feed.Image{Size: int64(len(img)), SHA256: feed.Hex(sha256.Sum256(img))}}, src
}

func noise(seed int64, n int) []byte {
	b := make([]byte, n)
	rand.New(rand.NewSource(seed)).Read(b)
	return b
}

const (
	superSize = 4352 << 10 // 1 MiB of tables, two full slots and 16 KiB to spare, about as tight as the phone
	sysSize   = 1400 << 10
	vndSize   = 256 << 10
)

type world struct {
	*phone
	e        *Engine
	old, vnd []byte
	kernel   []byte // everything after the boot header
}

// newWorld shrinks the real phone's layout to a few MiB, keeping its tables, its fragmented system_a, its stock
// partitions, and an other slot that claims to be bootable but is empty.
func newWorld(t *testing.T, seed int64) *world {
	t.Helper()
	f, err := os.Open("../lp/testdata/super-head.gz")
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	z, err := gzip.NewReader(f)
	if err != nil {
		t.Fatal(err)
	}
	b := make([]byte, superSize)
	if _, err := io.ReadFull(z, b[:405504]); err != nil {
		t.Fatal(err)
	}
	p := &power{left: -1, rng: rand.New(rand.NewSource(seed))}
	d := newDisk(p, b)
	m, err := lp.Read(d, 0)
	if err != nil {
		t.Fatal(err)
	}
	m.Devices[0].Size = superSize
	for i := range m.Partitions {
		m.Partitions[i].Extents = nil
	}
	set := func(n string, e ...lp.Extent) { m.Find(n).Extents = e }
	const kb = 2 // sectors
	set("product_a", lp.Extent{Start: 2048, Sectors: 700 * kb})
	set("system_a", lp.Extent{Start: 2048 + 700*kb, Sectors: 1000 * kb}, lp.Extent{Start: 2048 + 1956*kb, Sectors: 400 * kb})
	set("system_ext_a", lp.Extent{Start: 2048 + 1700*kb, Sectors: 100 * kb})
	set("vendor_a", lp.Extent{Start: 2048 + 2400*kb, Sectors: 256 * kb})
	set("system_b", lp.Extent{Start: 2048 + 1800*kb, Sectors: 60 * kb})
	for s := range m.SlotCount() {
		if err := m.Write(d, s); err != nil {
			t.Fatal(err)
		}
	}
	w := &world{old: noise(1, sysSize), vnd: noise(2, vndSize)}
	for n, c := range map[string][]byte{"system_a": w.old, "vendor_a": w.vnd, "product_a": noise(9, 700<<10)} {
		v, err := m.Open(d, n)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := v.WriteAt(c, 0); err != nil {
			t.Fatal(err)
		}
	}
	d.Sync()
	boot := noise(3, 64<<10)
	copy(boot, "ANDROID!")
	binary.LittleEndian.PutUint32(boot[40:], 2)
	clear(boot[64 : 64+512])
	copy(boot[64:], "bootopt=64S3,32N2,64N2 androidboot.selinux=enforcing buildvariant=user")
	vb := make([]byte, 4096)
	copy(vb, "AVB0")
	vb[123] = 3
	w.kernel = bytes.Clone(boot[4096:])
	w.phone = &phone{p: p, super: d, slots: [2]slotState{{15, 1, true}, {14, 7, false}}, state: State{Phase: Idle},
		parts: map[string]*disk{"boot_a": newDisk(p, boot), "boot_b": newDisk(p, noise(4, 64<<10)),
			"vbmeta_a": newDisk(p, vb), "vbmeta_b": newDisk(p, vb)}}
	w.e = &Engine{Super: d, Boot: w.phone, Store: w.phone, Release: func(string) error { return nil },
		DropCache: func() error { return nil }, Log: func(string, ...any) {},
		Part: func(n string) (Raw, error) { return w.parts[n], nil }}
	return w
}

// whole reports what is wrong with a slot: its own table, system (any of the given images), vendor or boot image.
func (w *world) whole(slot int, systems ...[]byte) error {
	m, err := lp.Read(w.super, slot)
	if err != nil {
		return err
	}
	for n, wants := range map[string][][]byte{"system": systems, "vendor": {w.vnd}} {
		v, err := m.Open(w.super, n+suffix(slot))
		if err != nil {
			return err
		}
		ok := false
		for _, want := range wants {
			got := make([]byte, len(want))
			if _, err := v.ReadAt(got, 0); err == nil && bytes.Equal(got, want) {
				ok = true
			}
		}
		if !ok {
			return fmt.Errorf("slot %d has a damaged %s", slot, n)
		}
	}
	if b := w.parts["boot"+suffix(slot)].now; string(b[:8]) != "ANDROID!" || !bytes.Equal(b[4096:], w.kernel) {
		return fmt.Errorf("slot %d has a damaged boot image", slot)
	}
	return nil
}

func (w *world) check(t *testing.T, imgs [2][]byte) {
	t.Helper()
	if err := w.whole(w.cur, imgs[w.cur]); err != nil {
		t.Fatal("BRICK: ", err)
	}
}

func always(int) bool { return true }

// install runs one update to the end from whatever state the phone is in.
func (w *world) install(r Release, src Source) error {
	v, s, err := w.e.Guard()
	if err != nil {
		return err
	}
	if v == Watch {
		return w.e.Commit()
	}
	if s.Installed == r.Version {
		return nil
	}
	if s.Phase != Staged || s.Version != r.Version {
		if _, err := w.e.Stage(r, src); err != nil {
			return err
		}
	}
	return w.e.Arm("")
}

func (w *world) finish(t *testing.T, r Release, src Source, imgs [2][]byte) {
	t.Helper()
	for range 4 {
		if err := w.install(r, src); err != nil {
			t.Fatal(err)
		}
		if w.state.Phase == Idle && w.state.Installed == r.Version {
			return
		}
		w.boot(t, always)
		w.check(t, imgs)
	}
	t.Fatalf("the update never finished: %+v", w.state)
}

func edited(old []byte, size int) []byte {
	n := append(noise(7, 40<<10), old...) // shifts the rest by ten blocks, as a new file early in the image does
	copy(n[600<<10:], noise(8, 90<<10))
	return n[:size]
}

// Two updates in a row, a to b and b back to a, losing power at every write of either one.
func TestPowerLossAtEveryWrite(t *testing.T) {
	one, two := edited(noise(1, sysSize), sysSize), edited(noise(5, sysSize), sysSize-32<<10)
	total := 0 // power cuts survived
	for run := range 16 {
		round := run % 2
		for cut := 0; ; cut++ {
			w := newWorld(t, int64(cut*31+run))
			imgs := [2][]byte{w.old, one}
			r, src := release(t, 1, one)
			if round == 1 {
				w.finish(t, r, src, imgs)
				imgs[0] = two
				r, src = release(t, 2, two)
			}
			w.p.left = cut
			var err error
			for range 4 {
				if err = w.install(r, src); err != nil || w.state.Installed == r.Version && w.state.Phase == Idle {
					break
				}
				w.boot(t, always)
			}
			if err == nil {
				total += cut
				if cut < 25 {
					t.Fatalf("round %d made only %d writes", round, cut)
				}
				break
			}
			if !errors.Is(err, errPower) {
				t.Fatalf("round %d cut %d: %v", round, cut, err)
			}
			w.powerOn(-1)
			// No slot the bootloader may fall back to can be half-written. The very first install starts with
			// an empty slot b that is wrongly marked bootable, until the second write corrects that.
			for s, st := range w.slots {
				if st.prio == 0 || round == 0 && s == 1 && cut < 2 {
					continue
				}
				if err := w.whole(s, imgs[s], w.old); err != nil {
					t.Fatalf("round %d cut %d: bootable but broken: %v", round, cut, err)
				}
			}
			w.boot(t, always)
			w.check(t, imgs)
			w.finish(t, r, src, imgs)
		}
	}
	t.Logf("%d power cuts survived", total)
}

func TestFailedTrialsReturnToTheOldSystem(t *testing.T) {
	img := edited(noise(1, sysSize), sysSize)
	for name, tc := range map[string]struct {
		starts func(int) bool
		after  func(*world) error
	}{
		"never starts":       {func(s int) bool { return s == 0 }, nil},
		"hangs after start":  {always, func(w *world) error { return nil }},
		"fails health check": {always, func(w *world) error { return w.e.Reject("no cellular") }},
	} {
		t.Run(name, func(t *testing.T) {
			w := newWorld(t, 1)
			r, src := release(t, 1, img)
			if _, err := w.e.Stage(r, src); err != nil {
				t.Fatal(err)
			}
			if err := w.e.Arm(""); err != nil {
				t.Fatal(err)
			}
			w.boot(t, tc.starts)
			if tc.after != nil {
				if v, _, err := w.e.Guard(); v != Watch || err != nil || w.cur != 1 {
					t.Fatalf("no trial: %v %v", v, err)
				}
				if err := tc.after(w); err != nil {
					t.Fatal(err)
				}
				w.boot(t, always) // restart without Commit
			}
			if w.cur != 0 {
				t.Fatal("did not return to the old slot")
			}
			w.check(t, [2][]byte{w.old, img})
			if v, s, err := w.e.Guard(); v != RolledBack || s.Phase != Failed || s.Reason == "" || err != nil {
				t.Fatalf("rollback not reported: %v %+v %v", v, s, err)
			}
			w.boot(t, always)
			if w.cur != 0 {
				t.Fatal("tried the failed slot again")
			}
		})
	}
}

func TestStageRefuses(t *testing.T) {
	img := edited(noise(1, sysSize), sysSize)
	for name, tc := range map[string]struct {
		img  []byte
		prep func(*world, *Release)
	}{
		"image larger than a slot":    {noise(6, 1600<<10), func(*world, *Release) {}},
		"stock data without approval": {img, func(_ *world, r *Release) { r.DropStock = false }},
		"verified boot enabled":       {img, func(w *world, _ *Release) { w.parts["vbmeta_b"].now[123] = 0 }},
		"undecided trial":             {img, func(w *world, _ *Release) { w.state.Phase = Trial }},
	} {
		t.Run(name, func(t *testing.T) {
			w := newWorld(t, 1)
			r, src := release(t, 1, tc.img)
			tc.prep(w, &r)
			super := bytes.Clone(w.super.now)
			if _, err := w.e.Stage(r, src); err == nil {
				t.Fatal("accepted")
			}
			if !bytes.Equal(super, w.super.now) {
				t.Fatal("wrote to super before refusing")
			}
			if a, _ := w.Active(); a != 0 {
				t.Fatal("left the phone on another slot")
			}
		})
	}
}

func TestCorruptWriteIsNeverArmed(t *testing.T) {
	w := newWorld(t, 1)
	r, src := release(t, 1, edited(w.old, sysSize))
	w.e.DropCache = func() error { // the storage returns something else than was written
		m, err := lp.Read(w.super, 0)
		if err != nil {
			return err
		}
		w.super.now[m.Find("system_b").Extents[0].Start*sec+5000] ^= 1
		return nil
	}
	if _, err := w.e.Stage(r, src); err == nil {
		t.Fatal("accepted a damaged image")
	}
	if err := w.e.Arm(""); err == nil {
		t.Fatal("armed a damaged image")
	}
}

func TestMovedDataIsReused(t *testing.T) {
	w := newWorld(t, 1)
	r, src := release(t, 1, edited(w.old, sysSize))
	st, err := w.e.Stage(r, src)
	if err != nil {
		t.Fatal(err)
	}
	if st.Reused < sysSize/2 {
		t.Fatalf("reused only %d of %d bytes although most blocks only moved", st.Reused, sysSize)
	}
}
