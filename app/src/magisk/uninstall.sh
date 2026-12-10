#!/system/bin/sh

MODDIR="${0%/*}"
PAYLOAD_REL="$(sed -n 's/^dir=//p' "$MODDIR/module.prop" | head -n 1 | tr -d '\r')"
case "$PAYLOAD_REL" in
  ""|/*|*..*) exit 0 ;;
esac
PAYLOAD_DIR="/data/$PAYLOAD_REL"
rm -rf "$PAYLOAD_DIR" "$PAYLOAD_DIR.new" "$PAYLOAD_DIR.old"
