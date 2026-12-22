package lp

import (
	"bytes"
	"compress/gzip"
	"io"
	"os"
	"testing"
)

type mem []byte

func (m mem) ReadAt(b []byte, off int64) (int, error)  { return copy(b, m[off:]), nil }
func (m mem) WriteAt(b []byte, off int64) (int, error) { return copy(m[off:], b), nil }
func (m mem) Sync() error                              { return nil }

// phoneHead is the start of a HiBreak Pro's super partition, before any change.
func phoneHead(t *testing.T) mem {
	t.Helper()
	f, err := os.Open("testdata/super-head.gz")
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	z, err := gzip.NewReader(f)
	if err != nil {
		t.Fatal(err)
	}
	b, err := io.ReadAll(z)
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func TestSerializeMatchesTheBytesAndroidWrote(t *testing.T) {
	d := phoneHead(t)
	g, err := readGeometry(d)
	if err != nil {
		t.Fatal(err)
	}
	for slot := range int(g.SlotCount) {
		for _, backup := range []bool{false, true} {
			raw, m, err := readCopy(d, g, slot, backup)
			if err != nil {
				t.Fatal(err)
			}
			out, err := m.serialize()
			if err != nil {
				t.Fatal(err)
			}
			if !bytes.Equal(raw, out) {
				t.Fatalf("slot %d backup %v: serialized metadata differs", slot, backup)
			}
		}
	}
}

func TestDamagedPrimaryFallsBackToBackup(t *testing.T) {
	d := phoneHead(t)
	g, _ := readGeometry(d)
	want, err := Read(d, 0)
	if err != nil {
		t.Fatal(err)
	}
	d[g.offset(0, false)+300] ^= 1
	got, err := Read(d, 0)
	if err != nil || got.String() != want.String() {
		t.Fatalf("backup not used: %v", err)
	}
	d[g.offset(0, true)+300] ^= 1
	if _, err := Read(d, 0); err == nil {
		t.Fatal("two damaged copies were accepted")
	}
}

func TestResizeRejectsMoreThanSuperHolds(t *testing.T) {
	m, err := Read(phoneHead(t), 0)
	if err != nil {
		t.Fatal(err)
	}
	before := m.String()
	if err := m.Resize("system_b", 11152616); err == nil {
		t.Fatal("grew past the end of super")
	}
	if m.String() != before {
		t.Fatal("a failed resize changed the layout")
	}
}
