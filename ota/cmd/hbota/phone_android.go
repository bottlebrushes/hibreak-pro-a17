package main

import (
	"context"
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"log"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"syscall"
	"time"

	"github.com/bottlebrushes/hibreak-pro-a17/ota/engine"
	"github.com/bottlebrushes/hibreak-pro-a17/ota/feed"
)

const (
	stateDir   = "/metadata/hbota" // survives /data being rolled back after a failed trial boot
	dataDir    = "/data/adb/hbota"
	blockDir   = "/dev/block/by-name/"
	mapperDir  = "/dev/block/mapper/"
	blkroset   = 0x125d
	blkflsbuf  = 0x1261
	bootLimit  = 6 * time.Minute // a normal start takes about 30 seconds
	settleTime = 3 * time.Minute
	radioLimit = 5 * time.Minute
)

var phoneCommands = map[string]func([]string) error{
	"check": check, "apply": apply, "status": status, "guard": guard, "watch": watch, "daemon": daemon,
}

type config struct {
	Feed      string `json:"feed"`
	PublicKey string `json:"public_key"`
	DropStock bool   `json:"drop_stock"` // the owner agreed to remove Bigme's unused product and system_ext
	Restart   string `json:"restart"`    // "tap" (default) or "night": while charging with the screen off
	Metered   bool   `json:"metered"`
}

func loadConfig() (c config, err error) {
	b, err := os.ReadFile(filepath.Join(dataDir, "config.json"))
	if err != nil {
		return c, err
	}
	return c, json.Unmarshal(b, &c)
}

func (c config) client() (*feed.Client, error) {
	key, err := base64.StdEncoding.DecodeString(c.PublicKey)
	if err != nil || len(key) != ed25519.PublicKeySize {
		return nil, errors.New("config: public_key is not valid")
	}
	// A static Go binary has no /etc/resolv.conf on Android, so ask netd's configured servers through the shell.
	tr := http.DefaultTransport.(*http.Transport).Clone()
	tr.ResponseHeaderTimeout = 30 * time.Second
	tr.DialContext = func(ctx context.Context, network, addr string) (net.Conn, error) {
		host, port, err := net.SplitHostPort(addr)
		if err != nil {
			return nil, err
		}
		if net.ParseIP(host) == nil {
			if host, err = resolve(host); err != nil {
				return nil, err
			}
		}
		return (&net.Dialer{Timeout: 15 * time.Second}).DialContext(ctx, network, net.JoinHostPort(host, port))
	}
	return &feed.Client{Base: c.Feed, Key: key, HTTP: &http.Client{Transport: tr}}, nil
}

var pingAddr = regexp.MustCompile(`^PING \S+ \(([0-9a-fA-F.:]+)\)`)

func resolve(host string) (string, error) {
	out, _ := exec.Command("/system/bin/ping", "-c1", "-W1", host).Output() // the reply does not matter
	if m := pingAddr.FindSubmatch(out); m != nil {
		return string(m[1]), nil
	}
	return "", fmt.Errorf("cannot resolve %s", host)
}

func sh(name string, args ...string) (string, error) {
	out, err := exec.Command(name, args...).CombinedOutput()
	s := strings.TrimSpace(string(out))
	if err != nil {
		return s, fmt.Errorf("%s %s: %w: %s", name, strings.Join(args, " "), err, s)
	}
	return s, nil
}

func getprop(n string) string { s, _ := sh("/system/bin/getprop", n); return s }

type block struct {
	*os.File
	size int64
}

func (b block) Size() int64 { return b.size }

func openBlock(name string) (block, error) {
	f, err := os.OpenFile(blockDir+name, os.O_RDWR, 0)
	if err != nil {
		return block{}, err
	}
	zero := int32(0)
	if err := ioctl(f, blkroset, &zero); err != nil {
		return block{}, errors.Join(err, f.Close())
	}
	n, err := f.Seek(0, 2)
	return block{f, n}, err
}

type bootctl struct{}

func (bootctl) run(args ...string) error { _, err := sh("/system/bin/bootctl", args...); return err }
func (bootctl) slot(arg string) (int, error) {
	s, err := sh("/system/bin/bootctl", arg)
	if err != nil {
		return 0, err
	}
	n, err := strconv.Atoi(s)
	if err != nil || n < 0 || n > 1 {
		return 0, fmt.Errorf("bootctl %s: unexpected answer %q", arg, s)
	}
	return n, nil
}
func (b bootctl) Current() (int, error) {
	n, err := b.slot("get-current-slot")
	if err == nil && getprop("ro.boot.slot_suffix") != [2]string{"_a", "_b"}[n] {
		err = errors.New("bootctl and ro.boot.slot_suffix disagree")
	}
	return n, err
}
func (b bootctl) Active() (int, error)  { return b.slot("get-active-boot-slot") }
func (b bootctl) MarkSuccessful() error { return b.run("mark-boot-successful") }
func (b bootctl) SetActive(s int) error {
	if err := b.run("set-active-boot-slot", strconv.Itoa(s)); err != nil {
		return err
	}
	if n, err := b.Active(); err != nil || n != s {
		return fmt.Errorf("slot %d did not become active: %w", s, err)
	}
	return nil
}
func (b bootctl) SetUnbootable(s int) error {
	return b.run("set-slot-as-unbootable", strconv.Itoa(s))
}

type store struct{}

func (store) Load() (s engine.State, err error) {
	b, err := os.ReadFile(stateDir + "/state.json")
	if errors.Is(err, fs.ErrNotExist) {
		return engine.State{Phase: engine.Idle}, nil
	}
	if err != nil {
		return s, err
	}
	return s, json.Unmarshal(b, &s)
}

func (store) Save(s engine.State) error {
	b, err := json.Marshal(s)
	if err != nil {
		return err
	}
	return writeFile(stateDir+"/state.json", b)
}

func writeFile(path string, b []byte) error {
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	f, err := os.OpenFile(path+".new", os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0o600)
	if err != nil {
		return err
	}
	_, err = f.Write(b)
	if err := errors.Join(err, f.Sync(), f.Close()); err != nil {
		return err
	}
	if err := os.Rename(path+".new", path); err != nil {
		return err
	}
	d, err := os.Open(dir)
	if err != nil {
		return err
	}
	return errors.Join(d.Sync(), d.Close())
}

func newEngine() (*engine.Engine, func() error, error) {
	super, err := openBlock("super")
	if err != nil {
		return nil, nil, err
	}
	return &engine.Engine{
		Super: super,
		Part:  func(n string) (engine.Raw, error) { return openBlock(n) },
		Boot:  bootctl{}, Store: store{}, Log: log.Printf,
		Release: func(n string) error {
			if _, err := os.Lstat(mapperDir + n); errors.Is(err, fs.ErrNotExist) {
				return nil
			}
			_, err := sh("/system/bin/dmctl", "delete", n)
			return err
		},
		DropCache: func() error { return ioctl(super.File, blkflsbuf, nil) },
	}, super.Close, nil
}

// locked runs f unless another hbota process is installing. The kernel drops the lock if the process dies.
func locked(f func() error) error {
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		return err
	}
	l, err := os.OpenFile(dataDir+"/lock", os.O_CREATE|os.O_RDWR, 0o600)
	if err != nil {
		return err
	}
	defer l.Close()
	if err := syscall.Flock(int(l.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		return errors.New("another update is running")
	}
	return f()
}

func check([]string) error {
	c, err := loadConfig()
	if err != nil {
		return err
	}
	return locked(func() error { return checkOnce(c) })
}

func checkOnce(c config) error {
	cl, err := c.client()
	if err != nil {
		return err
	}
	m, err := cl.Latest()
	if err != nil {
		return err
	}
	s, err := store{}.Load()
	if err != nil {
		return err
	}
	if len(m.APKs) > 0 {
		return installApps(cl, m)
	}
	if m.Version <= s.Installed || s.Version == m.Version && (s.Phase == engine.Staged || s.Phase == engine.Failed) {
		return nil
	}
	if s.Phase == engine.Trial {
		return nil
	}
	if n, _ := strconv.Atoi(batteryLevel()); n < 30 {
		return errors.New("battery is below 30%")
	}
	x, err := cl.Index(m.System)
	if err != nil {
		return err
	}
	e, done, err := newEngine()
	if err != nil {
		return err
	}
	defer done()
	start := time.Now()
	st, err := e.Stage(engine.Release{Version: m.Version, Name: m.Name, Image: *m.System, Index: x, DropStock: c.DropStock}, cl)
	if err != nil {
		return err
	}
	log.Printf("release %d is ready after %s; downloaded %d MiB", m.Version, time.Since(start).Round(time.Second), st.Downloaded>>20)
	notify("Update ready: "+m.Name, m.Changelog+"\nRestart from Magisk > Modules > HiBreak updates > Action.")
	return nil
}

func apply([]string) error {
	return locked(func() error {
		e, done, err := newEngine()
		if err != nil {
			return err
		}
		defer done()
		if err := e.Arm(radio()); err != nil {
			return err
		}
		return reboot()
	})
}

func reboot() error {
	syscall.Sync()
	_, err := sh("/system/bin/svc", "power", "reboot")
	return err
}

func status([]string) error {
	s, err := store{}.Load()
	if err != nil {
		return err
	}
	b, err := json.MarshalIndent(s, "", "  ")
	fmt.Println(string(b))
	return err
}

// guard prints "watch" when this boot is a trial.
func guard([]string) error {
	e, done, err := newEngine()
	if err != nil {
		return err
	}
	defer done()
	v, s, err := e.Guard()
	if err != nil {
		return err
	}
	switch v {
	case engine.Watch:
		fmt.Println("watch")
	case engine.RolledBack:
		fmt.Println("rolled-back", s.Reason)
	}
	return nil
}

func radio() string {
	reg, _ := sh("/system/bin/dumpsys", "telephony.registry")
	service := "out"
	if strings.Contains(reg, "mVoiceRegState=0(IN_SERVICE)") || strings.Contains(reg, "mDataRegState=0(IN_SERVICE)") {
		service = "in"
	}
	return strings.Trim(getprop("gsm.sim.state"), ",") + "/" + service
}

func batteryLevel() string {
	b, _ := os.ReadFile("/sys/class/power_supply/battery/capacity")
	return strings.TrimSpace(string(b))
}

func pid(name string) string { s, _ := sh("/system/bin/pidof", name); return s }

// healthy returns a reason to go back to the old system, or "".
func healthy(baseline string) string {
	for t := time.Now(); getprop("sys.boot_completed") != "1"; time.Sleep(2 * time.Second) {
		if time.Since(t) > bootLimit {
			return "Android did not finish starting"
		}
	}
	server := pid("system_server")
	for t := time.Now(); time.Since(t) < settleTime; time.Sleep(5 * time.Second) {
		if p := pid("system_server"); p == "" || p != server {
			return "Android restarted by itself"
		}
	}
	if pid("com.android.systemui") == "" {
		return "the system interface is not running"
	}
	if strings.HasSuffix(baseline, "/in") {
		for t := time.Now(); radio() != baseline; time.Sleep(5 * time.Second) {
			if airplane() {
				break
			}
			if time.Since(t) > radioLimit {
				return "cellular did not come back"
			}
		}
	}
	return ""
}

func watch([]string) error {
	s, err := store{}.Load()
	if err != nil {
		return err
	}
	e, done, err := newEngine()
	if err != nil {
		return err
	}
	defer done()
	if why := healthy(s.Baseline); why != "" {
		log.Print("going back: ", why)
		return errors.Join(e.Reject(why), reboot())
	}
	if err := e.Commit(); err != nil {
		return errors.Join(e.Reject("could not accept the update: "+err.Error()), reboot())
	}
	log.Printf("release %d accepted", s.Version)
	notify("Update installed", s.Name)
	return nil
}

func daemon([]string) error {
	for ; ; time.Sleep(30 * time.Minute) {
		c, err := loadConfig()
		if err != nil {
			log.Print(err)
			continue
		}
		if !c.Metered && metered() {
			continue
		}
		if err := locked(func() error { return checkOnce(c) }); err != nil {
			log.Print("check: ", err)
		}
		if s, err := (store{}).Load(); err == nil && s.Phase == engine.Staged && c.Restart == "night" && quiet() {
			if err := apply(nil); err != nil {
				log.Print("apply: ", err)
			}
		}
	}
}

func metered() bool {
	s, _ := sh("/system/bin/dumpsys", "connectivity")
	_, s, _ = strings.Cut(s, "Active default network: ")
	id, rest, _ := strings.Cut(s, "\n")
	for _, l := range strings.Split(rest, "\n") {
		if strings.Contains(l, "NetworkAgentInfo{") && strings.Contains(l, "network{"+strings.TrimSpace(id)+"}") {
			return !strings.Contains(l, "NOT_METERED")
		}
	}
	return true
}

// quiet is between 02:00 and 05:00, charging, with the screen off and no call.
func quiet() bool {
	h, _ := sh("/system/bin/date", "+%H")
	hour, err := strconv.Atoi(h)
	if err != nil || hour < 2 || hour >= 5 {
		return false
	}
	p, _ := sh("/system/bin/dumpsys", "power")
	r, _ := sh("/system/bin/dumpsys", "telephony.registry")
	return strings.Contains(p, "mIsPowered=true") && !strings.Contains(p, "mWakefulness=Awake") && !regexp.MustCompile(`mCallState=[12]`).MatchString(r)
}

func notify(title, text string) {
	if _, err := sh("/system/bin/cmd", "notification", "post", "-S", "bigtext", "-t", title, "hbota", text); err != nil {
		log.Print(err)
	}
}

func airplane() bool {
	s, _ := sh("/system/bin/settings", "get", "global", "airplane_mode_on")
	return s == "1"
}
