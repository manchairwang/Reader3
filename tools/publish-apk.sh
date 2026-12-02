#!/bin/bash
# 发布 APK：拷到 W: 发布目录 + 旧版归档 History/ + 安装到模拟器
# 用法: tools/publish-apk.sh [版本号]  (缺省从 app/build.gradle 取)
set -e
VER="${1:-$(grep -oP 'def version = "\K[0-9.]+' app/build.gradle)}"
SRC=$(ls -t "D:/Prj/ReaderWithPic/Reader3Pic/app/build/outputs/apk/app/debug/legado_app_${VER}."*.apk 2>/dev/null | head -1)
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
adb connect 192.168.1.11:5555 >/dev/null 2>&1
adb -s 192.168.1.11:5555 install -r "$(cygpath -w "$SRC" 2>/dev/null || echo "$SRC")" 2>&1 | tail -1 && \
  adb -s 192.168.1.11:5555 shell am start -n io.legado.app.debug/io.legado.app.ui.welcome.WelcomeActivity >/dev/null 2>&1 && \
  echo "已安装并启动(模拟器)" || echo "模拟器未装(可能离线)"
