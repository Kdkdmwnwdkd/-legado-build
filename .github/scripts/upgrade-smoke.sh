#!/usr/bin/env bash
# 旧数据升级冒烟测试。由 .github/workflows/upgrade-smoke.yml 调用。
#
# 目标：在真的 R8 release 包上，塞入「旧版本字段名」的偏好数据再启动，
# 拦住「有数据就崩、清数据才好」这类升级回归（例如 3.26.12182220 的
# ReadRecentVisualSnapshot 字段被混淆成 a/b/c 导致 name.trim() NPE）。
#
# 流程：
#   1. 安装 x86_64 release（minifyEnabled=true）
#   2. 首启走完引导，生成真实的数据库与偏好文件
#   3. adb root 后把数据目录拉回主机，注入旧字段名 JSON（upgrade-smoke-seed.py）
#   4. 把旧数据推回设备，覆盖安装同一个包，冷启动并访问各 tab
#   5. 断言进程存活、crash buffer 无 FATAL EXCEPTION

set +e

PKG=com.shimmer.reader
OUT=upgrade-smoke-out
rm -rf "$OUT"
mkdir -p "$OUT"

FAIL=0
note() { echo "$*" | tee -a "$OUT/report.txt"; }

APK=$(find app/build/outputs/apk/app/release -name '*.apk' 2>/dev/null | head -n 1)
if [ -z "$APK" ]; then
  APK=$(find app/build/outputs/apk -path '*release*' -name '*.apk' 2>/dev/null | head -n 1)
fi
note "APK=$APK"
if [ -z "$APK" ]; then
  note "::error::没有找到 release APK"
  exit 1
fi

ACT="$(adb shell cmd package resolve-activity --brief -c android.intent.category.LAUNCHER "$PKG" 2>/dev/null | tail -n 1 | tr -d '\r')"
case "$ACT" in
  */*) ;;
  *) ACT="$PKG/com.shimmer.reader.ui.welcome.WelcomeActivity" ;;
esac
note "component=$ACT"

shot() {
  adb shell screencap -p "/sdcard/$1.png" >/dev/null 2>&1
  adb pull "/sdcard/$1.png" "$OUT/$1.png" >/dev/null 2>&1
}

dump_ui() {
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
  adb shell cat /sdcard/ui.xml 2>/dev/null > "$OUT/ui-$1.xml"
  local texts
  texts=$(grep -o 'text="[^"]*"' "$OUT/ui-$1.xml" 2>/dev/null | sed 's/text="//;s/"$//' | grep -v '^$' | head -c 300 | tr '\n' '|')
  note "UI[$1] texts=$texts"
}

tap_text() {
  local labels="$1"
  local tag="${2:-tap}"
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
  adb shell cat /sdcard/ui.xml 2>/dev/null > "$OUT/ui-$tag.xml"
  local pos
  pos=$(python3 - "$labels" "$OUT/ui-$tag.xml" <<'PYEOF'
import re, sys
labels = sys.argv[1].split('|')
try:
    s = open(sys.argv[2], encoding='utf-8', errors='ignore').read()
except Exception:
    s = ''
for node in re.findall(r'<node\b[^>]*>', s):
    m = re.search(r'text="([^"]*)"', node)
    if not m or m.group(1) not in labels:
        continue
    b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node)
    if b:
        x1, y1, x2, y2 = map(int, b.groups())
        print((x1 + x2) // 2, (y1 + y2) // 2)
        break
PYEOF
)
  if [ -n "$pos" ]; then
    note "tap[$tag] '$labels' at $pos"
    adb shell input tap $pos
    return 0
  fi
  note "tap[$tag] '$labels' not found"
  return 1
}

# ---------- 1. 安装 release 并生成首启数据 ----------
note "== install release =="
adb install -r "$APK" > "$OUT/install-1.txt" 2>&1
if ! grep -q "Success" "$OUT/install-1.txt"; then
  cat "$OUT/install-1.txt" | tee -a "$OUT/report.txt"
  note "::error::release APK 安装失败"
  exit 1
fi

adb logcat -c; adb logcat -b crash -c
adb shell am start -W -n "$ACT" > "$OUT/launch-1.txt" 2>&1
sleep 5
dump_ui "first-1"
tap_text "同意|AGREE|Agree|接受|Allow" "agree"
sleep 3
dump_ui "first-2"
tap_text "关闭|Close|CLOSE|确定|知道了|跳过" "close"
sleep 2
dump_ui "first-3"
tap_text "取消|CANCEL|Cancel|暂不|跳过" "cancel"
sleep 4
shot "shot-1-first-launch"
note "first-launch pid=$(adb shell pidof $PKG)"
if [ -z "$(adb shell pidof $PKG)" ]; then
  note "::error::首启就退出了"
  adb logcat -d -b crash -v threadtime > "$OUT/crash-first.txt" 2>/dev/null
  exit 1
fi

# ---------- 2. 拉取基础数据，注入旧 JSON ----------
note "== pull base data =="
adb shell am force-stop "$PKG"
sleep 2
adb root > "$OUT/root.txt" 2>&1
adb wait-for-device
sleep 2

adb shell "tar -cf /data/local/tmp/upgrade-smoke-base.tar -C /data/data/$PKG files shared_prefs databases" > "$OUT/tar-base.txt" 2>&1
adb exec-out "cat /data/local/tmp/upgrade-smoke-base.tar" > "$OUT/base-data.tar" 2>/dev/null
rm -rf /tmp/upgrade-smoke-data && mkdir -p /tmp/upgrade-smoke-data
tar -xf "$OUT/base-data.tar" -C /tmp/upgrade-smoke-data 2> "$OUT/tar-base-extract.txt"
ls /tmp/upgrade-smoke-data/shared_prefs | tee -a "$OUT/report.txt"

note "== seed legacy json =="
python3 .github/scripts/upgrade-smoke-seed.py /tmp/upgrade-smoke-data 2>&1 | tee -a "$OUT/seed.txt"
if [ "${PIPESTATUS[0]}" != "0" ]; then
  note "::error::注入旧数据失败"
  exit 1
fi

# ---------- 3. 写回设备，覆盖安装后重新启动 ----------
note "== push legacy data =="
tar -cf "$OUT/legacy-data.tar" -C /tmp/upgrade-smoke-data . 2>/dev/null
adb push "$OUT/legacy-data.tar" /data/local/tmp/upgrade-smoke-legacy.tar > "$OUT/push-data.txt" 2>&1
adb shell "am force-stop $PKG"
sleep 1
adb shell "rm -rf /data/data/$PKG/files /data/data/$PKG/shared_prefs /data/data/$PKG/databases" 2>&1 | tee -a "$OUT/report.txt"
adb shell "tar -xf /data/local/tmp/upgrade-smoke-legacy.tar -C /data/data/$PKG && chown -R \$(stat -c %u:%g /data/data/$PKG) /data/data/$PKG && restorecon -R /data/data/$PKG" 2>&1 | tee -a "$OUT/report.txt"

note "== upgrade install =="
adb install -r -d "$APK" > "$OUT/install-2.txt" 2>&1
if ! grep -q "Success" "$OUT/install-2.txt"; then
  cat "$OUT/install-2.txt" | tee -a "$OUT/report.txt"
  note "::error::覆盖安装失败"
  exit 1
fi

# ---------- 4. 冷启动 + 访问各 tab ----------
adb logcat -c; adb logcat -b crash -c
adb shell am start -W -n "$ACT" > "$OUT/launch-2.txt" 2>&1
sleep 5
shot "shot-2-after-upgrade-5s"
dump_ui "upgrade-1"
tap_text "关闭|Close|CLOSE|确定|知道了|跳过|以后再说" "upgrade-close"
sleep 3
dump_ui "upgrade-2"
tap_text "取消|CANCEL|Cancel|暂不|以后再说" "upgrade-cancel"
sleep 4
shot "shot-3-after-upgrade-12s"
note "pid@12s=$(adb shell pidof $PKG)"

# 各 tab（与 emulator-smoke.sh 相同的实测比例）：我的 -> 发现 -> 书架 -> 搜索
SIZE=$(adb shell wm size | grep -oE '[0-9]+x[0-9]+' | tail -1)
W=${SIZE%x*}
H=${SIZE#*x}
TAB_Y=$((H * 94 / 100))
tap_tab() {
  adb shell input tap $((W * $1 / 100)) "$TAB_Y"
  sleep 5
  shot "$2"
  note "pid after tab $1%: $(adb shell pidof $PKG)"
}
tap_tab 73 "shot-4-mine"
tap_tab 29 "shot-5-discovery"
tap_tab 14 "shot-6-bookshelf"
tap_tab 88 "shot-7-search"

sleep 4
PID_FINAL=$(adb shell pidof $PKG | tr -d '\r')
note "pid@final=$PID_FINAL"

# ---------- 5. 判定 ----------
adb logcat -d -v threadtime > "$OUT/logcat.txt" 2>/dev/null
adb logcat -d -b crash -v threadtime > "$OUT/crash.txt" 2>/dev/null
adb shell dumpsys activity exit-info "$PKG" > "$OUT/exit-info.txt" 2>/dev/null

# crash buffer 里只统计本次启动之后的内容（启动前已清空）
CRASH_HITS=$(grep -cE "FATAL EXCEPTION" "$OUT/crash.txt" 2>/dev/null)
note "crash-buffer FATAL count=$CRASH_HITS"

if [ -z "$PID_FINAL" ]; then
  note "::error::升级后应用进程不存在（启动即闪退/被杀）"
  FAIL=1
fi
if [ "${CRASH_HITS:-0}" != "0" ]; then
  note "::error::升级后出现 FATAL EXCEPTION"
  FAIL=1
fi
grep -nE "FATAL EXCEPTION|NullPointerException|ClassCastException|IllegalArgumentException" "$OUT/crash.txt" 2>/dev/null | head -40 | tee -a "$OUT/report.txt"

if [ "$FAIL" = "0" ]; then
  note "RESULT: PASS - 旧数据升级后正常进入且未崩溃"
else
  note "RESULT: FAIL"
fi
exit $FAIL
