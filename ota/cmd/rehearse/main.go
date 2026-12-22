// rehearse runs a complete update against image files instead of a phone. State is kept on disk, so the process
// can be killed at any moment and started again, as a phone that loses power would be.
//
//	rehearse init  -dir D -head super-head.img -system old.img -vendor vendor.img -boot boot.img
//	rehearse serve -dir FEED -listen 127.0.0.1:8137
//	rehearse stage -dir D -feed URL -key PUBLIC
//	rehearse boot  -dir D            start the active slot, run the guard and accept the update
//	rehearse dump  -dir D -part system_b -size N   write a partition to stdout
package main

import (
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"io/fs"
	"log"
	"net/http"
	"os"
	"path/filepath"

	"github.com/bottlebrushes/hibreak-pro-a17/ota/engine"
	"github.com/bottlebrushes/hibreak-pro-a17/ota/feed"
	"github.com/bottlebrushes/hibreak-pro-a17/ota/lp"
)

type file struct{ *os.File }

func (f file) Size() int64 {
	st, err := f.Stat()
	if err != nil {
		log.Fatal(err)
	}
	return st.Size()
}

type phone struct {
	dir   string
	State engine.State
	Slots [2]int // priority; 0 is unbootable
	Slot  int
}

func (p *phone) write() error {
	b, err := json.Marshal(p)
	if err != nil {
		return err
	}
	n := filepath.Join(p.dir, "phone.json")
	return errors.Join(os.WriteFile(n+".new", b, 0o600), os.Rename(n+".new", n))
}
func (p *phone) Load() (engine.State, error) { return p.State, nil }
func (p *phone) Save(s engine.State) error   { p.State = s; return p.write() }
func (p *phone) Current() (int, error)       { return p.Slot, nil }
func (p *phone) MarkSuccessful() error       { return nil }
func (p *phone) SetUnbootable(s int) error   { p.Slots[s] = 0; return p.write() }
func (p *phone) SetActive(s int) error {
	p.Slots[s], p.Slots[1-s] = 15, min(p.Slots[1-s], 14)
	return p.write()
}
func (p *phone) Active() (int, error) {
	if p.Slots[1] > p.Slots[0] {
		return 1, nil
	}
	return 0, nil
}

func open(dir, n string) file {
	f, err := os.OpenFile(filepath.Join(dir, n), os.O_RDWR|os.O_CREATE, 0o600)
	if err != nil {
		log.Fatal(err)
	}
	return file{f}
}

func must(err error) {
	if err != nil {
		log.Fatal(err)
	}
}

func main() {
	log.SetFlags(log.Ltime)
	if len(os.Args) < 2 {
		log.Fatal("rehearse init|serve|stage|boot|dump")
	}
	fl := flag.NewFlagSet(os.Args[1], flag.ExitOnError)
	dir := fl.String("dir", "", "work directory")
	head, system, vendor, boot := fl.String("head", "", ""), fl.String("system", "", ""), fl.String("vendor", "", ""), fl.String("boot", "", "")
	url, key := fl.String("feed", "", ""), fl.String("key", "", "")
	part, size := fl.String("part", "", ""), fl.Int64("size", 0, "")
	listen := fl.String("listen", "", "")
	fl.Parse(os.Args[2:])
	if os.Args[1] == "serve" {
		log.Fatal(http.ListenAndServe(*listen, http.FileServer(http.Dir(*dir))))
	}

	p := &phone{dir: *dir, Slots: [2]int{15, 14}, State: engine.State{Phase: engine.Idle}}
	if b, err := os.ReadFile(filepath.Join(*dir, "phone.json")); err == nil {
		must(json.Unmarshal(b, p))
	} else if !errors.Is(err, fs.ErrNotExist) {
		log.Fatal(err)
	}
	super := open(*dir, "super.img")
	e := &engine.Engine{Super: super, Boot: p, Store: p, Log: log.Printf,
		Part:    func(n string) (engine.Raw, error) { return open(*dir, n+".img"), nil },
		Release: func(string) error { return nil }, DropCache: func() error { return nil }}

	switch os.Args[1] {
	case "init":
		b, err := os.ReadFile(*head)
		must(err)
		_, err = super.WriteAt(b, 0)
		must(err)
		m, err := lp.Read(super, 0)
		must(err)
		must(super.Truncate(int64(m.Devices[0].Size)))
		for n, src := range map[string]string{"system_a": *system, "vendor_a": *vendor} {
			v, err := m.Open(super, n)
			must(err)
			f, err := os.Open(src)
			must(err)
			_, err = io.CopyBuffer(struct{ io.Writer }{io.NewOffsetWriter(v, 0)}, struct{ io.Reader }{f}, make([]byte, 4<<20))
			must(err)
		}
		b, err = os.ReadFile(*boot)
		must(err)
		must(os.WriteFile(filepath.Join(*dir, "boot_a.img"), b, 0o600))
		must(os.WriteFile(filepath.Join(*dir, "boot_b.img"), make([]byte, len(b)), 0o600))
		vb := make([]byte, 4096)
		copy(vb, "AVB0")
		vb[123] = 3
		for _, s := range []string{"a", "b"} {
			must(os.WriteFile(filepath.Join(*dir, "vbmeta_"+s+".img"), vb, 0o600))
		}
		must(p.write())
		fmt.Print(m)
	case "stage":
		pub, err := base64.StdEncoding.DecodeString(*key)
		must(err)
		c := &feed.Client{Base: *url, Key: ed25519.PublicKey(pub), HTTP: http.DefaultClient}
		m, err := c.Latest()
		must(err)
		x, err := c.Index(m.System)
		must(err)
		st, err := e.Stage(engine.Release{Version: m.Version, Name: m.Name, Image: *m.System, Index: x, DropStock: true}, c)
		must(err)
		log.Printf("staged release %d: %+v", m.Version, st)
		must(e.Arm(""))
	case "boot":
		p.Slot, _ = p.Active()
		v, _, err := e.Guard()
		must(err)
		if v == engine.Watch {
			must(e.Commit())
		}
		m, err := lp.Read(super, p.Slot)
		must(err)
		log.Printf("running slot %d: %+v", p.Slot, p.State)
		fmt.Print(m)
	case "dump":
		m, err := lp.Read(super, p.Slot)
		must(err)
		v, err := m.Open(super, *part)
		must(err)
		if *size == 0 {
			*size = v.Size()
		}
		_, err = io.CopyBuffer(struct{ io.Writer }{os.Stdout}, struct{ io.Reader }{io.NewSectionReader(v, 0, *size)}, make([]byte, 4<<20))
		must(err)
	}
}
