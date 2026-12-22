// hbota publishes HiBreak Pro updates (on the build server) and installs them (on the phone).
package main

import (
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"strings"
	"time"

	"github.com/bottlebrushes/hibreak-pro-a17/ota/feed"
)

const usage = `On the build server:
  hbota keygen -key FILE                       create the signing key and print the public key
  hbota publish -key FILE -feed DIR -name NAME -commit SHA -changelog TEXT
                (-system system.img | APK_JSON...)   sign and publish one release
  hbota serve -feed DIR -listen ADDR:PORT      serve a feed, read-only
On the phone, as root:
  hbota check          look for a release; install apps, or prepare a system update
  hbota apply          restart into a prepared system update
  hbota status         print the state as JSON
  hbota guard|watch    used by the Magisk module during boot
  hbota daemon         install updates at night while charging
`

func main() {
	if len(os.Args) < 2 {
		fmt.Fprint(os.Stderr, usage)
		os.Exit(2)
	}
	cmds := map[string]func([]string) error{"keygen": keygen, "publish": publish, "serve": serve}
	for n, f := range phoneCommands {
		cmds[n] = f
	}
	f, ok := cmds[os.Args[1]]
	if !ok {
		fmt.Fprint(os.Stderr, usage)
		os.Exit(2)
	}
	if err := f(os.Args[2:]); err != nil {
		fmt.Fprintln(os.Stderr, "hbota:", err)
		os.Exit(1)
	}
}

func keygen(args []string) error {
	fs := flag.NewFlagSet("keygen", flag.ExitOnError)
	path := fs.String("key", "", "new private key file")
	fs.Parse(args)
	pub, key, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		return err
	}
	f, err := os.OpenFile(*path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		return err
	}
	_, err = f.WriteString(base64.StdEncoding.EncodeToString(key.Seed()) + "\n")
	if err := errors.Join(err, f.Sync(), f.Close()); err != nil {
		return err
	}
	fmt.Println(base64.StdEncoding.EncodeToString(pub))
	return nil
}

func readKey(path string) (ed25519.PrivateKey, error) {
	b, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	seed, err := base64.StdEncoding.DecodeString(strings.TrimSpace(string(b)))
	if err != nil || len(seed) != ed25519.SeedSize {
		return nil, errors.New("not a signing key: " + path)
	}
	return ed25519.NewKeyFromSeed(seed), nil
}

func publish(args []string) error {
	fs := flag.NewFlagSet("publish", flag.ExitOnError)
	keyPath := fs.String("key", "", "signing key")
	dir := fs.String("feed", "", "feed directory")
	m := feed.Manifest{Device: feed.Device, Created: time.Now().UTC().Truncate(time.Second)}
	fs.StringVar(&m.Name, "name", "", "release name")
	fs.StringVar(&m.Commit, "commit", "", "source commit")
	fs.StringVar(&m.Changelog, "changelog", "", "what changed")
	system := fs.String("system", "", "raw ext4 system image")
	fs.Parse(args)
	if *dir == "" || m.Name == "" || m.Commit == "" || m.Changelog == "" {
		return errors.New("publish needs -feed, -name, -commit and -changelog")
	}
	key, err := readKey(*keyPath)
	if err != nil {
		return err
	}
	d := feed.Dir(*dir)
	cur, err := d.Current(key.Public().(ed25519.PublicKey))
	if err != nil {
		return err
	}
	m.Version = 1
	if cur != nil {
		m.Version = cur.Version + 1
	}
	if *system != "" {
		if err := isExt4(*system); err != nil {
			return err
		}
		im, st, err := d.AddImage(*system)
		if err != nil {
			return err
		}
		m.System = im
		fmt.Printf("system: %d chunks, %d new, %d MiB added to the feed\n", st.Chunks, st.NewChunks, st.Downloaded>>20)
	}
	for _, a := range fs.Args() {
		var apk struct {
			Path string `json:"path"`
			feed.APK
		}
		if err := json.Unmarshal([]byte(a), &apk); err != nil {
			return err
		}
		if apk.Package == "" || apk.VersionCode <= 0 {
			return errors.New("an app needs package and version_code")
		}
		if apk.SHA256, apk.Size, err = d.AddAPK(apk.Path); err != nil {
			return err
		}
		m.APKs = append(m.APKs, apk.APK)
	}
	if err := d.Release(&m, key); err != nil {
		return err
	}
	fmt.Printf("published release %d (%s)\n", m.Version, m.Name)
	return nil
}

func isExt4(path string) error {
	f, err := os.Open(path)
	if err != nil {
		return err
	}
	defer f.Close()
	b := make([]byte, 2)
	if _, err := f.ReadAt(b, 1080); err != nil && err != io.EOF {
		return err
	}
	if b[0] != 0x53 || b[1] != 0xef {
		return errors.New(path + " is not a raw ext4 image")
	}
	return nil
}

func serve(args []string) error {
	fs := flag.NewFlagSet("serve", flag.ExitOnError)
	dir := fs.String("feed", "", "feed directory")
	addr := fs.String("listen", "", "address and port; use a private network address")
	fs.Parse(args)
	files := http.FileServer(http.Dir(*dir))
	return (&http.Server{Addr: *addr, ReadHeaderTimeout: 10 * time.Second, Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodGet || strings.HasSuffix(r.URL.Path, "/") {
			http.NotFound(w, r)
			return
		}
		log.Printf("%s %s %s", r.RemoteAddr, r.URL.Path, r.Header.Get("Range"))
		files.ServeHTTP(w, r)
	})}).ListenAndServe()
}
