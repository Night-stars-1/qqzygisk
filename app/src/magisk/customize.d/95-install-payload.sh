# 安装可热重载载荷，并为每个宿主放置资源注入用的模块 APK。
# 由 ZygoteLoader 生成的 customize.sh 在 90-restore-module-permission.sh 之后执行。

# 与 module.prop 的 dir=（zygisk { dir = ... }）保持一致：ZygoteLoader 运行时从 /data/<dir> 加载载荷
PAYLOAD_REL="$(grep_prop dir "$MODPATH/module.prop")"
case "$PAYLOAD_REL" in
  ""|/*|*..*) abort "! Invalid dir in module.prop: '$PAYLOAD_REL'" ;;
esac
PAYLOAD_DIR="/data/$PAYLOAD_REL"
PAYLOAD_NEXT="${PAYLOAD_DIR}.new"
PAYLOAD_OLD="${PAYLOAD_DIR}.old"

ui_print "- Installing reloadable payload to $PAYLOAD_DIR"
rm -rf "$PAYLOAD_NEXT" "$PAYLOAD_OLD"
mkdir -p "$PAYLOAD_NEXT" || abort "! Failed to create payload staging directory"

[ -f "$MODPATH/module.prop" ] || abort "! module.prop not found"
[ -f "$MODPATH/entrypoint" ] || abort "! entrypoint not found"
cp -af "$MODPATH/module.prop" "$MODPATH/entrypoint" "$PAYLOAD_NEXT/" || abort "! Failed to copy payload metadata"

DEX_FOUND=false
for DEX_FILE in "$MODPATH"/classes*.dex; do
  [ -f "$DEX_FILE" ] || continue
  cp -af "$DEX_FILE" "$PAYLOAD_NEXT/" || abort "! Failed to copy $(basename "$DEX_FILE")"
  DEX_FOUND=true
done
[ "$DEX_FOUND" = true ] || abort "! No classes*.dex payload found"

[ -d "$MODPATH/packages" ] || abort "! packages directory not found"
if [ -d "$PAYLOAD_DIR/packages" ]; then
  # An empty directory means all package hooks were disabled in the WebUI.
  cp -af "$PAYLOAD_DIR/packages" "$PAYLOAD_NEXT/" || abort "! Failed to preserve packages"
else
  cp -af "$MODPATH/packages" "$PAYLOAD_NEXT/" || abort "! Failed to copy packages"
fi
[ ! -d "$MODPATH/lib" ] || cp -af "$MODPATH/lib" "$PAYLOAD_NEXT/" || abort "! Failed to copy native libraries"

if [ -f "$PAYLOAD_DIR/config.properties" ]; then
  cp -af "$PAYLOAD_DIR/config.properties" "$PAYLOAD_NEXT/config.properties" || abort "! Failed to preserve config.properties"
else
  : > "$PAYLOAD_NEXT/config.properties" || abort "! Failed to create config.properties"
fi

set_perm_recursive "$PAYLOAD_NEXT" 0 0 0755 0644
set_perm "$PAYLOAD_NEXT/config.properties" 0 0 0600

if [ -d "$PAYLOAD_DIR" ]; then
  mv "$PAYLOAD_DIR" "$PAYLOAD_OLD" || abort "! Failed to stage old payload"
fi
if ! mv "$PAYLOAD_NEXT" "$PAYLOAD_DIR"; then
  [ ! -d "$PAYLOAD_OLD" ] || mv "$PAYLOAD_OLD" "$PAYLOAD_DIR"
  abort "! Failed to activate new payload"
fi
rm -rf "$PAYLOAD_OLD"

# 资源注入用的模块 APK 副本：每个宿主各放一份。
# 应用无权读取其它应用的数据目录，所以不能用一份公共副本；
# 目录名里的零宽空格（U+200B）用于避开宿主自己的目录清理逻辑，
# 必须与 ModuleUtils.HOST_MODULE_APK_SUFFIX 保持一致。
MODULE_APK_DIR="mmkv$(printf '\342\200\213')"

place_module_apk() {
  PKG="$1"
  PKG_DIR="/data/user/0/$PKG"
  if [ ! -d "$PKG_DIR" ]; then
    ui_print "- $PKG not installed, skip module apk copy"
    return 0
  fi
  DEST="$PKG_DIR/files/$MODULE_APK_DIR/fugfhj"
  mkdir -p "${DEST%/*}" || return 1
  cp -f "$MODPATH/module.apk" "$DEST" || return 1
  # 属主必须取宿主数据目录本身的 uid/gid（ps -ef 的 $2 是 PID，不是 uid）
  OWNER=$(stat -c %u "$PKG_DIR" 2>/dev/null)
  GROUP=$(stat -c %g "$PKG_DIR" 2>/dev/null)
  if [ -z "$OWNER" ] || [ -z "$GROUP" ]; then
    ui_print "! Failed to resolve uid of $PKG"
    return 1
  fi
  chown "$OWNER:$GROUP" "${DEST%/*}" "$DEST" || return 1
  chmod 0700 "${DEST%/*}"
  chmod 0600 "$DEST"
  restorecon -RF "${DEST%/*}" 2>/dev/null
  ui_print "- module apk copy for $PKG (uid=$OWNER): $DEST"
}

place_module_apk com.tencent.mobileqq
place_module_apk com.tencent.mm
place_module_apk com.ss.android.ugc.aweme
