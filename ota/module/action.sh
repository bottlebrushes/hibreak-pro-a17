#!/system/bin/sh
MODDIR=${0%/*}
if "$MODDIR/hbota" status | grep -q '"phase": "staged"'; then
  echo "Restarting into the update..."
  exec "$MODDIR/hbota" apply
fi
echo "Checking for updates..."
"$MODDIR/hbota" check && "$MODDIR/hbota" status
