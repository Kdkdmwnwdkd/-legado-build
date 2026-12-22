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

# 反复识别并关闭弹窗（隐私协议 / 帮助 / 本地密码 / 更新日志 等）。
# 每轮只 dump 一次界面，按优先级取第一个能点到的按钮，优先「取消/关闭」避免副作用。
dismiss_dialogs() {
  local prefix="$1"
  local rounds="${2:-10}"
  # Wait 是模拟器慢时系统弹出的「System UI isn't responding / System UI 无响应」的等待按钮，
  # 必须排在流程前面处理；否则 uiautomator 抓到的全是系统弹窗，测不到应用。
  local labels="取消|CANCEL|Cancel|暂不|以后再说|Wait|等待|关闭|Close|CLOSE|知道了|跳过|同意|AGREE|Agree|接受|确定|OK|好的"
  local i=1
  local empty=0
  while [ "$i" -le "$rounds" ]; do
    if tap_first "$labels" "$prefix-$i"; then
      sleep 3
      empty=0
      i=$((i + 1))
      continue
    fi
    # dump 出空文件多半是 uiautomator 自己超时/崩了，重试几次
    if [ ! -s "$OUT/ui-$prefix-$i.xml" ] && [ "$empty" -lt 3 ]; then
      empty=$((empty + 1))
      sleep 3
      continue
    fi
    note "dismiss[$prefix] 无弹窗，共 $((i-1)) 轮"
    return 0
  done
  note "dismiss[$prefix] 达到最大轮数 $rounds"
}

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

tap_first() {
  local labels="$1"
  local tag="${2:-tap}"
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
  adb shell cat /sdcard/ui.xml 2>/dev/null > "$OUT/ui-$tag.xml"
  local out
  out=$(python3 - "$labels" "$OUT/ui-$tag.xml" <<'PYEOF'
import re, sys
labels = sys.argv[1].split('|')
try:
    s = open(sys.argv[2], encoding='utf-8', errors='ignore').read()
except Exception:
    s = ''
nodes = re.findall(r'<node\b[^>]*>', s)
def find(label):
    for node in nodes:
        m = re.search(r'text="([^"]*)"', node)
        if not m or m.group(1).strip() != label:
            continue
        b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node)
        if b:
            x1, y1, x2, y2 = map(int, b.groups())
            return (x1 + x2) // 2, (y1 + y2) // 2
    return None
for label in labels:
    p = find(label)
    if p:
        print(p[0], p[1], label)
        break
PYEOF
)
  if [ -n "$out" ]; then
    note "tap_first[$tag] $out"
    set -- $out
    adb shell input tap "$1" "$2"
    return 0
  fi
  note "tap_first[$tag] not found"
  return 1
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

# 等系统 UI 稳定（模拟器刚开机时常弹「System UI isn't responding」，会挡住后续 dump）
wait_system_idle() {
  local n=0
  while [ "$n" -lt 12 ]; do
    if adb shell dumpsys window 2>/dev/null | grep -qE "mCurrentFocus=.*Launcher|mCurrentFocus=.*launcher"; then
      return 0
    fi
    sleep 5
    n=$((n + 1))
  done
}

# ---------- 1. 安装 release 并生成首启数据 ----------
note "== install release =="
wait_system_idle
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
dismiss_dialogs "first" 8
sleep 3
shot "shot-1-first-launch"
dump_ui "first-final"
if grep -qE "isn't responding|无响应|System UI|用户隐私与协议" "$OUT/ui-first-final.xml" 2>/dev/null; then
  note "::error::首启界面未稳定（仍是系统弹窗/隐私弹窗），本轮无效"
  FAIL=1
fi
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

# 备份应用数据目录的 SELinux 上下文：tar 解包出来的文件会带 root/shell 的标签，
# 直接 restorecon 可能丢掉 app_data_file 的 MLS category，导致应用读不到 old prefs，
# 所以恢复后要按原目录上下文 chcon 回去。
DIR_CTX=$(adb shell "ls -dZ /data/data/$PKG" 2>/dev/null | grep -oE 'u:object_r:[^ ]+' | head -n 1 | tr -d '\r')
note "data dir context=$DIR_CTX"
# 必须在解包前记录应用 uid：主机 tar 里的 owner 是 runner 的 1001，
# 解包会把 /data/data/<pkg> 本身也改成 1001（模拟器里是 radio），
# 事后按 stat 取 uid 会把整个目录 chown 错，应用就再也读不到自己的数据。
APP_OWNER=$(adb shell "stat -c %u:%g /data/data/$PKG" 2>/dev/null | tr -d '\r')
note "app data owner=$APP_OWNER"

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
OWNER_SPEC="${APP_OWNER:-10216:10216}"
adb shell "tar -xf /data/local/tmp/upgrade-smoke-legacy.tar -C /data/data/$PKG && chown -R $OWNER_SPEC /data/data/$PKG && chmod -R u+rwX /data/data/$PKG && restorecon -R /data/data/$PKG" 2>&1 | tee -a "$OUT/report.txt"
if [ -n "$DIR_CTX" ]; then
  adb shell "chcon -R $DIR_CTX /data/data/$PKG/shared_prefs /data/data/$PKG/files /data/data/$PKG/databases" 2>&1 | tee -a "$OUT/report.txt"
fi
{
  echo "--- restored local.xml ---"
  adb shell "cat /data/data/$PKG/shared_prefs/local.xml" 2>&1
  echo "--- restored prefs perms ---"
  adb shell "ls -laZ /data/data/$PKG/shared_prefs" 2>&1
} > "$OUT/restored-prefs.txt"
grep -E "privacyPolicyOk|appVersionCode|firstOpen" "$OUT/restored-prefs.txt" | head -10 | tee -a "$OUT/report.txt"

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
# 恢复出来的 local.xml 里 privacyPolicyOk=false 才应该弹隐私协议；
# 如果又弹了，说明旧数据没被应用读到（权限/属主/SELinux 或注入路径有问题），
# 这个测试就失去意义了，必须直接失败。
if grep -q "用户隐私与协议" "$OUT/ui-upgrade-1.xml" 2>/dev/null; then
  note "::error::升级后仍弹出隐私协议，旧数据未被应用读取（检查属主/SELinux）"
  FAIL=1
fi
dismiss_dialogs "upgrade" 8
sleep 4
shot "shot-3-after-upgrade-12s"
dump_ui "upgrade-final"
if grep -qE "isn't responding|无响应|System UI|用户隐私与协议" "$OUT/ui-upgrade-final.xml" 2>/dev/null; then
  note "::error::升级后界面未稳定（仍是系统弹窗/隐私弹窗），本轮无效"
  FAIL=1
fi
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
# 58% 是「阅读记录」页：上次 3.26.12182220 就是在这里 buildDashboard 读旧快照时崩的
tap_tab 58 "shot-4b-readrecord"
dump_ui "readrecord"
if grep -qE "旧版测试书|老读者" "$OUT/ui-readrecord.xml" 2>/dev/null; then
  note "旧数据已生效：阅读记录页读到了注入的旧 JSON（目标/快照）"
else
  note "::warning::阅读记录页未看到注入的旧数据文案（可能未渲染或数据没读到）"
fi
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

# crash buffer 里只统计本次启动之后的内容（启动前已清空）。
# 注意：uiautomator dump 自身会偶发崩溃并写进 crash buffer，必须按进程名过滤，
# 只统计 Process: com.shimmer.reader 的条目。
CRASH_HITS=$(grep -cE "Process: ${PKG}(,|$)" "$OUT/crash.txt" 2>/dev/null)
note "app FATAL count=$CRASH_HITS"

if [ -z "$PID_FINAL" ]; then
  note "::error::升级后应用进程不存在（启动即闪退/被杀）"
  FAIL=1
fi
if [ "${CRASH_HITS:-0}" != "0" ]; then
  note "::error::升级后应用出现 FATAL EXCEPTION"
  FAIL=1
fi
grep -nE "Process: ${PKG}" -A 4 "$OUT/crash.txt" 2>/dev/null | head -20 | tee -a "$OUT/report.txt"

if [ "$FAIL" = "0" ]; then
  note "RESULT: PASS - 旧数据升级后正常进入且未崩溃"
else
  note "RESULT: FAIL"
fi
exit $FAIL
