#!/system/bin/sh
set -eu
f=/vendor/lib64/libmtk-ril.so
dst=/mnt/phh/hibreak-eaic2.so
[ "$(getprop ro.build.id)" = CP2A.260605.016 ] || exit 0
[ ! -e "$dst" ] || exit 0
[ "$f" -ef /mnt/phh/_vendor_lib64_libmtk-ril.so ] || exit 0
if pidof mtkfusionrild >/dev/null; then exit 0; fi
hash() { sha256sum "$1" | cut -d' ' -f1; }
[ "$(hash "$f")" = da0a8c78a938f1798730845f587d00651b82a263b242a212610981c69887f724 ] || exit 0
cp "$f" "$dst"
printf 2 | dd of="$dst" bs=1 seek=1074482 conv=notrunc 2>/dev/null
[ "$(hash "$dst")" = bdef66e65832bfc63879e5e89e683ee458c1622055c4c2acbd6abf7b3ada570d ] || exit 0
chmod 0644 "$dst"
chcon u:object_r:vendor_file:s0 "$dst"
mount -o bind "$dst" "$f"
