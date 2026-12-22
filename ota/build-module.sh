#!/usr/bin/env bash
# Build the Magisk module. Usage: ota/build-module.sh OUTPUT.zip
set -euo pipefail
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
out=$(realpath -m "${1:?output zip}")
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cp "$here"/module/* "$tmp/"
(cd "$here" && GOOS=android GOARCH=arm64 CGO_ENABLED=0 go build -trimpath -ldflags='-s -w' -o "$tmp/hbota" ./cmd/hbota)
chmod 755 "$tmp/hbota" "$tmp"/*.sh
rm -f "$out"
(cd "$tmp" && python3 -c 'import os,sys,zipfile
z = zipfile.ZipFile(sys.argv[1], "w", zipfile.ZIP_DEFLATED)
for n in sorted(os.listdir(".")): z.write(n)
z.close()' "$out")
echo "$out"
