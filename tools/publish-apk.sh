#!/bin/bash
# 发布 APK：拷到 W: 发布目录 + 旧版归档 History/ + 安装到模拟器
# 用法: tools/publish-apk.sh [版本号]  (缺省从 app/build.gradle 取)
set -e
VER="${1:-$(grep -oP 'def version = "\K[0-9.]+' app/build.gradle)}"
SRC_REL=$(ls -t "D:/Prj/ReaderWithPic/Reader3Pic/app/build/outputs/apk/app/release/legado_app_${VER}."*.apk 2>/dev/null | head -1)
SRC_DBG=$(ls -t "D:/Prj/ReaderWithPic/Reader3Pic/app/build/outputs/apk/app/debug/legado_app_${VER}."*.apk 2>/dev/null | head -1)
SRC="${SRC_REL:-$SRC_DBG}"
if [ -n "$SRC_REL" ]; then PKG=io.legado.app.release; else PKG=io.legado.app.debug; fi
DEST_DIR='W:/Others/Incoming/PRJ/Reader3pic'
HIST_DIR="$DEST_DIR/History"
DEST="$DEST_DIR/Reader3Pic_Android_${VER}.apk"

[ -f "$SRC" ] || { echo "✗ 找不到 $SRC"; exit 1; }

# 旧版归档: 发布目录里所有旧版本 APK 移入 History
cd "$DEST_DIR"
for old in Reader3Pic_Android_*.apk; do
  [ -e "$old" ] || continue
  mv -f "$old" History/
  echo "归档: $old → History/"
done

# 发布新版
cp "$SRC" "$DEST"
echo "发布: $DEST"

# 安装到模拟器(失败不阻塞, 可能没开机)
# 自动取 VM IP(DHCP 会变): 优先 MuMuManager 查 VM 内 wlan0, 取不到则用已连接的 *:5555 设备
MUMU="${MUMU_MANAGER:-/d/Software/MuMu/nx_main/MuMuManager.exe}"
EMU_IP=$([ -x "$MUMU" ] && "$MUMU" sh -v 0 -c "ip -4 addr show wlan0" 2>/dev/null | grep -oP 'inet \K[0-9.]+' | head -1)
EMU_IP=${EMU_IP:-${EMU:-}}
[ -n "$EMU_IP" ] || EMU_IP=$(adb devices 2>/dev/null | awk '/:5555[[:space:]]+device/{sub(":5555","",$1); print $1; exit}')
DEV="${EMU_IP:+$EMU_IP:5555}"
if [ -n "$DEV" ]; then
  adb connect "$DEV" >/dev/null 2>&1
  adb -s "$DEV" install -r "$(cygpath -w "$SRC" 2>/dev/null || echo "$SRC")" 2>&1 | tail -1 && \
    adb -s "$DEV" shell am start -n "$PKG/io.legado.app.ui.welcome.WelcomeActivity" >/dev/null 2>&1 && \
    echo "已安装并启动(模拟器 $DEV)" || echo "模拟器未装(可能离线)"
else
  echo "模拟器未装(未找到 VM IP)"
fi
