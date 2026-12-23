package main

import (
	"bytes"
	"errors"
	"fmt"
	"io"
	"log"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/bottlebrushes/hibreak-pro-a17/ota/feed"
)

const services = "enabled_accessibility_services"

// installedVersion returns -1 if pkg is not installed; 0 is a valid version code.
func installedVersion(pkg string) int64 {
	s, _ := sh("/system/bin/pm", "list", "packages", "--show-versioncode", pkg)
	m := regexp.MustCompile(`(?m)^package:` + regexp.QuoteMeta(pkg) + ` versionCode:(\d+)`).FindStringSubmatch(s)
	if m == nil {
		return -1
	}
	n, _ := strconv.ParseInt(m[1], 10, 64)
	return n
}

func pmInstall(apk []byte, extra ...string) error {
	args := append([]string{"install", "-r", "-S", strconv.Itoa(len(apk))}, extra...)
	c := exec.Command("/system/bin/pm", args...)
	c.Stdin = bytes.NewReader(apk)
	out, err := c.CombinedOutput()
	if err != nil || !bytes.Contains(out, []byte("Success")) {
		return fmt.Errorf("pm install: %w: %s", err, bytes.TrimSpace(out))
	}
	return nil
}

// installApps updates apps without a restart. If one does not work, its previous APK goes back.
func installApps(c *feed.Client, m *feed.Manifest) error {
	failed, _ := os.ReadFile(filepath.Join(dataDir, "failed-apps"))
	if strings.TrimSpace(string(failed)) == strconv.FormatInt(m.Version, 10) {
		return nil
	}
	var updated []string
	for _, a := range m.APKs {
		have := installedVersion(a.Package)
		if have >= a.VersionCode {
			continue
		}
		if have < 0 {
			return fmt.Errorf("%s is not installed", a.Package)
		}
		apk, err := c.APK(a)
		if err != nil {
			return err
		}
		if err := replaceApp(a, apk); err != nil {
			notify("App update failed", a.Package+" was put back: "+err.Error())
			return errors.Join(err, writeFile(filepath.Join(dataDir, "failed-apps"), []byte(strconv.FormatInt(m.Version, 10))))
		}
		log.Printf("%s: %d -> %d", a.Package, have, a.VersionCode)
		updated = append(updated, a.Package+" "+a.VersionName)
	}
	if updated != nil {
		notify("Apps updated: "+m.Name, m.Changelog+"\n"+strings.Join(updated, ", "))
	}
	return nil
}

func replaceApp(a feed.APK, apk []byte) error {
	p, err := sh("/system/bin/pm", "path", a.Package)
	if err != nil || strings.Count(p, "package:") != 1 {
		return fmt.Errorf("%s: expected one installed APK: %s", a.Package, p)
	}
	oldPath := strings.TrimPrefix(p, "package:")
	f, err := os.Open(oldPath)
	if err != nil {
		return err
	}
	old, err := io.ReadAll(f)
	f.Close()
	if err != nil {
		return err
	}
	access, err := sh("/system/bin/settings", "get", "secure", services)
	if err != nil {
		return err
	}
	bound := strings.Contains(access, a.Package+"/")
	err = pmInstall(apk)
	if err == nil {
		err = appWorks(a, access, bound)
	}
	if err == nil {
		return nil
	}
	var back error
	if strings.HasPrefix(oldPath, "/data/") {
		back = pmInstall(old, "-d")
	} else {
		_, back = sh("/system/bin/pm", "uninstall-system-updates", a.Package)
	}
	_, set := sh("/system/bin/settings", "put", "secure", services, access)
	return errors.Join(err, back, set)
}

// appWorks waits for an accessibility app to be running again and to stay up.
func appWorks(a feed.APK, access string, bound bool) error {
	if v := installedVersion(a.Package); v != a.VersionCode {
		return fmt.Errorf("version is %d, expected %d", v, a.VersionCode)
	}
	if !bound {
		return nil
	}
	if now, _ := sh("/system/bin/settings", "get", "secure", services); now != access {
		if _, err := sh("/system/bin/settings", "put", "secure", services, access); err != nil {
			return err
		}
	}
	var running string
	var since time.Time
	for t := time.Now(); time.Since(t) < time.Minute; time.Sleep(time.Second) {
		p := pid(a.Package)
		if p == "" || p != running {
			running, since = p, time.Now()
		} else if time.Since(since) > 15*time.Second {
			return nil
		}
	}
	return errors.New(a.Package + " does not keep running")
}
