#!/usr/bin/env bash
# Check a built system image and publish it to the private update feed.
# Usage: ota/publish-ota.sh --name NAME --changelog TEXT --image system.img
#
# Environment:
#   HBOTA_FEED       feed directory (required); must not be a public location, see ota/README.md
#   HBOTA_KEY        signing key made by `hbota keygen` (default ~/.config/hbota/signing.key)
#   OFFLINE_CHECK    path of offline-check.sh (required)
#   PHONE_SNAPSHOT   phone partitions for offline-check.sh (default /data/hibreak/phone)
#   BASELINE         image the phone already runs; failures it shares do not block publishing
#   MAX_IMAGE_BYTES  largest image a slot holds (default: the HiBreak Pro B651 with two vendor partitions)
set -euo pipefail
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
name='' changelog='' image=''
while (($#)); do
  case $1 in
    --name) name=$2; shift 2 ;;
    --changelog) changelog=$2; shift 2 ;;
    --image) image=$2; shift 2 ;;
    *) sed -n '2,11p' "$0" >&2; exit 2 ;;
  esac
done
[[ $name && $changelog && $image ]] || { sed -n '2,11p' "$0" >&2; exit 2; }
: "${HBOTA_FEED:?}" "${OFFLINE_CHECK:?}"
key=${HBOTA_KEY:-$HOME/.config/hbota/signing.key}
max=${MAX_IMAGE_BYTES:-5760557056}

[[ -z $(git -C "$here" status --porcelain) ]] || { echo "commit your changes first: releases name their source commit" >&2; exit 1; }
commit=$(git -C "$here" rev-parse HEAD)
size=$(stat -c %s "$image")
((size <= max)) || { echo "image is $size bytes; a slot holds $max" >&2; exit 1; }

nice -n 15 ionice -c3 "$OFFLINE_CHECK" "$image" "${PHONE_SNAPSHOT:-/data/hibreak/phone}" ${BASELINE:+"$BASELINE"}
image=$(realpath "$image")
(cd "$here" && exec nice -n 15 go run ./cmd/hbota publish -key "$key" -feed "$HBOTA_FEED" \
  -name "$name" -commit "$commit" -changelog "$changelog" -system "$image")
