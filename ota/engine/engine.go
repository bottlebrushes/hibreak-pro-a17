// Package engine installs a system image into the inactive slot and runs the trial boot that decides
// whether to keep it.
//
// Safety rules, checked by the power-loss tests:
//   - the running slot's partitions and extents are never written;
//   - before the inactive slot is touched it is marked unbootable, and it is only made active after its
//     system, vendor and boot images have been read back and match;
//   - during the trial boot the old slot is already the active one, so any reset returns to it.
package engine

import (
	"bytes"
	"crypto/sha256"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"sort"

	"github.com/bottlebrushes/hibreak-pro-a17/ota/chunk"
	"github.com/bottlebrushes/hibreak-pro-a17/ota/feed"
	"github.com/bottlebrushes/hibreak-pro-a17/ota/lp"
)

type BootControl interface {
	Current() (int, error)
	Active() (int, error)
	SetActive(slot int) error
	SetUnbootable(slot int) error
	MarkSuccessful() error // for the running slot
}

type Phase string

const (
	Idle    Phase = "idle"
	Writing Phase = "writing" // the inactive slot is incomplete
	Staged  Phase = "staged"  // verified and ready to try
	Trial   Phase = "trial"   // told the phone to boot it
	Failed  Phase = "failed"  // the trial went back to the old slot
)

type State struct {
	Phase     Phase  `json:"phase"`
	From      int    `json:"from"`
	To        int    `json:"to"`
	Version   int64  `json:"version"`   // being installed
	Installed int64  `json:"installed"` // running and accepted
	Name      string `json:"name"`
	Armed     bool   `json:"armed"` // the switch to the new slot was completed
	Reason    string `json:"reason,omitempty"`
	Baseline  string `json:"baseline,omitempty"` // health before the update, for comparison
}

// Store keeps State across reboots; Save must be atomic and durable.
type Store interface {
	Load() (State, error)
	Save(State) error
}

type Source interface {
	Chunks(x *chunk.Index, refs []chunk.Ref, f func(chunk.Ref, []byte) error) error
}

type Engine struct {
	Super lp.Dev
	Part  func(name string) (Raw, error) // physical partitions
	Boot  BootControl
	Store Store
	// Release drops kernel mappings of a logical partition before its extents change.
	Release func(name string) error
	// DropCache makes the next reads of Super and physical partitions come from storage.
	DropCache func() error
	Log       func(format string, a ...any)
}

type Raw interface {
	lp.Dev
	Size() int64
	Close() error
}

func suffix(slot int) string { return [2]string{"_a", "_b"}[slot] }

const sys, vnd = "system", "vendor"

// stockOnly are Bigme partitions that this ROM never mounts: its system image carries both.
var stockOnly = []string{"product", "system_ext"}

// MaxSystem is the largest image both slots can hold next to two vendor partitions.
func MaxSystem(m *lp.Metadata, cur int) (sectors uint64, err error) {
	v := m.Find(vnd + suffix(cur))
	if v == nil || len(v.Extents) == 0 {
		return 0, errors.New("engine: the running slot has no vendor partition")
	}
	d := m.Devices[0]
	return (d.Size/lp.Sector - d.FirstSector - 2*v.Sectors()) / 2 / 8 * 8, nil
}

// layout makes room for a system image of the given size in the inactive slot.
func (e *Engine) layout(cur int, size int64, dropStock bool) (*lp.Metadata, error) {
	m, err := lp.Read(e.Super, cur)
	if err != nil {
		return nil, err
	}
	oth := 1 - cur
	limit, err := MaxSystem(m, cur)
	if err != nil {
		return nil, err
	}
	need := uint64(size+lp.Sector-1) / lp.Sector
	if need > limit {
		return nil, fmt.Errorf("engine: image needs %d sectors, a slot holds %d", need, limit)
	}
	vendor := m.Find(vnd + suffix(cur)).Sectors()
	want := map[string]uint64{}
	for _, n := range stockOnly {
		for s := range 2 {
			if p := m.Find(n + suffix(s)); p != nil && len(p.Extents) > 0 {
				if !dropStock {
					return nil, fmt.Errorf("engine: %s still holds stock data; run setup first", p.Name)
				}
				want[p.Name] = 0
			}
		}
	}
	if p := m.Find(sys + suffix(oth)); p == nil {
		return nil, errors.New("engine: super has no system partition for the other slot")
	} else if p.Sectors() < need || p.Sectors() > limit {
		want[p.Name] = need
	}
	if p := m.Find(vnd + suffix(oth)); p == nil {
		return nil, errors.New("engine: super has no vendor partition for the other slot")
	} else if p.Sectors() != vendor {
		want[p.Name] = vendor
	}
	before := fmt.Sprint(m.Find(sys+suffix(cur)).Extents, m.Find(vnd+suffix(cur)).Extents)
	if len(want) > 0 {
		names := make([]string, 0, len(want))
		for n := range want {
			names = append(names, n)
			if err := e.Release(n); err != nil {
				return nil, fmt.Errorf("engine: %s is in use: %w", n, err)
			}
		}
		// Shrink first so growing partitions can use the space.
		sort.Slice(names, func(i, j int) bool {
			if want[names[i]] != want[names[j]] {
				return want[names[i]] < want[names[j]]
			}
			return names[i] < names[j]
		})
		for _, n := range names {
			if err := m.Resize(n, 0); err != nil {
				return nil, err
			}
		}
		for _, n := range names {
			if err := m.Resize(n, want[n]); err != nil {
				return nil, err
			}
		}
	}
	if after := fmt.Sprint(m.Find(sys+suffix(cur)).Extents, m.Find(vnd+suffix(cur)).Extents); after != before {
		return nil, errors.New("engine: refusing a layout that moves the running system")
	}
	// Each slot boots with its own copy of the table. Write the other slot's copies first and the running
	// slot's last. This also finishes a layout change that lost power between slots.
	for i := 1; i <= m.SlotCount(); i++ {
		slot := (cur + i) % m.SlotCount()
		if have, err := lp.Read(e.Super, slot); err == nil && have.String() == m.String() {
			continue
		} else if err != nil {
			return nil, err
		}
		if err := m.Write(e.Super, slot); err != nil {
			return nil, err
		}
	}
	return m, nil
}

type Release struct {
	Version   int64
	Name      string
	Image     feed.Image
	Index     *chunk.Index
	DropStock bool
}

type Stats struct{ Reused, Downloaded, Present int64 }

// Stage installs a release into the inactive slot. It can be rerun after any interruption.
func (e *Engine) Stage(r Release, src Source) (Stats, error) {
	var st Stats
	cur, err := e.Boot.Current()
	if err != nil {
		return st, err
	}
	s, err := e.Store.Load()
	if err != nil {
		return st, err
	}
	if s.Phase == Trial {
		return st, errors.New("engine: a trial boot is still being decided")
	}
	act, err := e.Boot.Active()
	if err != nil {
		return st, err
	}
	if act != cur {
		return st, fmt.Errorf("engine: running slot %s is not the active slot", suffix(cur))
	}
	for _, sl := range []int{0, 1} {
		if err := e.verificationOff(sl); err != nil {
			return st, err
		}
	}
	oth := 1 - cur
	s = State{Phase: Writing, From: cur, To: oth, Version: r.Version, Name: r.Name, Installed: s.Installed}
	if err := e.Store.Save(s); err != nil {
		return st, err
	}
	if err := e.Boot.SetUnbootable(oth); err != nil {
		return st, err
	}
	m, err := e.layout(cur, r.Image.Size, r.DropStock)
	if err != nil {
		return st, err
	}
	for _, p := range []string{sys, vnd} {
		if err := e.Release(p + suffix(oth)); err != nil {
			return st, err
		}
	}
	dst, err := m.Open(e.Super, sys+suffix(oth))
	if err != nil {
		return st, err
	}
	old, err := m.Open(e.Super, sys+suffix(cur))
	if err != nil {
		return st, err
	}
	if st, err = e.fill(dst, old, r.Index, src); err != nil {
		return st, err
	}
	if err := e.copyVendor(m, cur, oth); err != nil {
		return st, err
	}
	bootSum, err := e.copyBoot(cur, oth)
	if err != nil {
		return st, err
	}
	if err := errors.Join(dst.Sync(), e.DropCache()); err != nil {
		return st, err
	}
	if h, err := hashOf(io.NewSectionReader(dst, 0, r.Image.Size)); err != nil {
		return st, err
	} else if feed.Hex(h) != r.Image.SHA256 {
		return st, errors.New("engine: the written system image does not match the release")
	}
	if err := e.sameVendor(m, cur, oth); err != nil {
		return st, err
	}
	if h, err := e.partHash("boot" + suffix(oth)); err != nil {
		return st, err
	} else if h != bootSum {
		return st, errors.New("engine: the written boot image does not match")
	}
	s.Phase = Staged
	return st, e.Store.Save(s)
}

func (e *Engine) fill(dst, old *lp.View, x *chunk.Index, src Source) (Stats, error) {
	var st Stats
	where := map[chunk.Hash][]int64{} // destinations still to be written
	refs := map[chunk.Hash]chunk.Ref{}
	var off int64
	for _, r := range x.Refs {
		where[r.Hash] = append(where[r.Hash], off)
		refs[r.Hash] = r
		off += int64(r.Len())
	}
	// Keep what an interrupted run already wrote.
	buf := make([]byte, 64*chunk.Block)
	off = 0
	for _, r := range x.Refs {
		b := buf[:r.Len()]
		if _, err := dst.ReadAt(b, off); err != nil {
			return st, err
		}
		if sha256.Sum256(b) == r.Hash {
			w := where[r.Hash]
			for i, o := range w {
				if o == off {
					where[r.Hash] = append(w[:i], w[i+1:]...)
					break
				}
			}
			st.Present += int64(len(b))
		}
		off += int64(r.Len())
	}
	put := func(h chunk.Hash, b []byte) error {
		for _, o := range where[h] {
			if _, err := dst.WriteAt(b, o); err != nil {
				return err
			}
		}
		delete(where, h)
		return nil
	}
	for h, w := range where {
		if len(w) == 0 {
			delete(where, h)
		}
	}
	if len(where) > 0 {
		err := chunk.Split(io.NewSectionReader(old, 0, old.Size()), func(_ int64, b []byte) error {
			h := chunk.Hash(sha256.Sum256(b))
			if n := len(where[h]); n > 0 {
				st.Reused += int64(n * len(b))
				return put(h, b)
			}
			return nil
		})
		if err != nil {
			return st, err
		}
	}
	missing := make([]chunk.Ref, 0, len(where))
	for h := range where {
		missing = append(missing, refs[h])
		st.Downloaded += int64(refs[h].CLen)
	}
	sort.Slice(missing, func(i, j int) bool {
		a, b := missing[i], missing[j]
		return a.Pack < b.Pack || a.Pack == b.Pack && a.Off < b.Off
	})
	e.Log("system: %d MiB already there, %d MiB from the running slot, %d MiB to download",
		st.Present>>20, st.Reused>>20, st.Downloaded>>20)
	return st, src.Chunks(x, missing, func(r chunk.Ref, b []byte) error { return put(r.Hash, b) })
}

func hashOf(r io.Reader) ([32]byte, error) {
	h := sha256.New()
	_, err := io.CopyBuffer(h, struct{ io.Reader }{r}, make([]byte, 4<<20))
	return [32]byte(h.Sum(nil)), err
}

func (e *Engine) vendors(m *lp.Metadata, cur, oth int) (a, b *lp.View, err error) {
	if a, err = m.Open(e.Super, vnd+suffix(cur)); err != nil {
		return
	}
	b, err = m.Open(e.Super, vnd+suffix(oth))
	return
}

func (e *Engine) copyVendor(m *lp.Metadata, cur, oth int) error {
	a, b, err := e.vendors(m, cur, oth)
	if err != nil {
		return err
	}
	x, y := make([]byte, 4<<20), make([]byte, 4<<20)
	for off := int64(0); off < a.Size(); off += int64(len(x)) {
		n := min(int64(len(x)), a.Size()-off)
		if _, err := a.ReadAt(x[:n], off); err != nil {
			return err
		}
		if _, err := b.ReadAt(y[:n], off); err != nil {
			return err
		}
		if !bytes.Equal(x[:n], y[:n]) {
			if _, err := b.WriteAt(x[:n], off); err != nil {
				return err
			}
		}
	}
	return nil
}

func (e *Engine) sameVendor(m *lp.Metadata, cur, oth int) error {
	a, b, err := e.vendors(m, cur, oth)
	if err != nil {
		return err
	}
	ha, err := hashOf(io.NewSectionReader(a, 0, a.Size()))
	if err != nil {
		return err
	}
	hb, err := hashOf(io.NewSectionReader(b, 0, b.Size()))
	if err == nil && ha != hb {
		err = errors.New("engine: the vendor copy does not match")
	}
	return err
}

// Without this flag Android's init answers an early fatal error by opening recovery, where the phone would
// wait for a person. With it, init restarts, the bootloader counts a failed try and falls back to the old slot.
const fatalFlag = "androidboot.init_fatal_reboot_target=shell"

func withFatalFlag(img []byte) error {
	if len(img) < 1660 || string(img[:8]) != "ANDROID!" || binary.LittleEndian.Uint32(img[40:]) != 2 {
		return errors.New("engine: boot image is not header version 2")
	}
	f := img[64 : 64+512]
	line := string(bytes.TrimRight(f, "\x00"))
	if bytes.Contains(f, []byte("androidboot.init_fatal_reboot_target=")) {
		return nil
	}
	if len(line)+1+len(fatalFlag) >= len(f) {
		return errors.New("engine: no room in the kernel command line")
	}
	copy(f, line+" "+fatalFlag)
	return nil
}

// copyBoot carries the running, Magisk-patched boot image to the other slot, so root survives the switch.
func (e *Engine) copyBoot(cur, oth int) (sum [32]byte, err error) {
	src, err := e.Part("boot" + suffix(cur))
	if err != nil {
		return sum, err
	}
	defer src.Close()
	dst, err := e.Part("boot" + suffix(oth))
	if err != nil {
		return sum, err
	}
	defer dst.Close()
	if src.Size() != dst.Size() {
		return sum, errors.New("engine: boot partitions differ in size")
	}
	img := make([]byte, src.Size())
	if _, err := src.ReadAt(img, 0); err != nil {
		return sum, err
	}
	if err := withFatalFlag(img); err != nil {
		return sum, err
	}
	if _, err := dst.WriteAt(img, 0); err != nil {
		return sum, err
	}
	return sha256.Sum256(img), dst.Sync()
}

func (e *Engine) partHash(name string) (h [32]byte, err error) {
	p, err := e.Part(name)
	if err != nil {
		return h, err
	}
	defer p.Close()
	return hashOf(io.NewSectionReader(p, 0, p.Size()))
}

// verificationOff refuses to continue unless verified boot is disabled in the slot's vbmeta: this ROM is not
// signed with Bigme's key, so the slot could not mount it.
func (e *Engine) verificationOff(slot int) error {
	p, err := e.Part("vbmeta" + suffix(slot))
	if err != nil {
		return err
	}
	defer p.Close()
	b := make([]byte, 124)
	if _, err := p.ReadAt(b, 0); err != nil {
		return err
	}
	if string(b[:4]) != "AVB0" || binary.BigEndian.Uint32(b[120:]) != 3 {
		return fmt.Errorf("engine: vbmeta%s does not have verification disabled", suffix(slot))
	}
	return nil
}

// Arm switches to the staged slot. The caller reboots.
func (e *Engine) Arm(baseline string) error {
	s, err := e.Store.Load()
	if err != nil {
		return err
	}
	cur, err := e.Boot.Current()
	if err != nil {
		return err
	}
	if s.Phase != Staged || s.From != cur {
		return fmt.Errorf("engine: nothing is ready to install (%s)", s.Phase)
	}
	s.Phase, s.Baseline, s.Armed = Trial, baseline, false
	if err := e.Store.Save(s); err != nil {
		return err
	}
	if err := e.Boot.SetActive(s.To); err != nil {
		return err
	}
	s.Armed = true
	return e.Store.Save(s)
}

type Verdict int

const (
	Nothing    Verdict = iota
	Watch              // running the new slot: call Commit when healthy, otherwise reboot
	RolledBack         // back on the old slot
)

// Guard runs early in every boot, before the health check. In a trial boot it makes the old slot active again,
// so a crash, hang or forced restart from here on returns to it.
func (e *Engine) Guard() (Verdict, State, error) {
	s, err := e.Store.Load()
	if err != nil || s.Phase != Trial {
		return Nothing, s, err
	}
	cur, err := e.Boot.Current()
	if err != nil {
		return Nothing, s, err
	}
	if cur == s.To {
		return Watch, s, e.Boot.SetActive(s.From)
	}
	if !s.Armed { // lost power before the switch finished; the staged slot is still good
		act, err := e.Boot.Active()
		if err != nil {
			return Nothing, s, err
		}
		if act != cur {
			if err := e.Boot.SetActive(cur); err != nil {
				return Nothing, s, err
			}
		}
		s.Phase = Staged
		return Nothing, s, e.Store.Save(s)
	}
	if err := errors.Join(e.Boot.SetActive(cur), e.Boot.SetUnbootable(s.To)); err != nil {
		return RolledBack, s, err
	}
	s.Phase = Failed
	if s.Reason == "" {
		s.Reason = "the new system did not finish starting"
	}
	return RolledBack, s, e.Store.Save(s)
}

// Commit keeps the new slot.
func (e *Engine) Commit() error {
	s, err := e.Store.Load()
	if err != nil {
		return err
	}
	cur, err := e.Boot.Current()
	if err != nil {
		return err
	}
	if s.Phase != Trial || cur != s.To {
		return errors.New("engine: no trial boot to accept")
	}
	if err := e.Boot.SetActive(cur); err != nil {
		return err
	}
	if err := e.Boot.MarkSuccessful(); err != nil {
		return err
	}
	return e.Store.Save(State{Phase: Idle, From: cur, To: cur, Installed: s.Version, Name: s.Name})
}

// Reject records why the trial failed. The old slot is already active; the caller reboots.
func (e *Engine) Reject(reason string) error {
	s, err := e.Store.Load()
	if err != nil {
		return err
	}
	s.Reason = reason
	return errors.Join(e.Boot.SetActive(s.From), e.Store.Save(s))
}
