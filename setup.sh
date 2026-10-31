#!/usr/bin/env bash
# ============================================================
#  PadKeyMap 一键部署 / 自检脚本
#  用途：把「语言切换键 → Win 键」这套链路一键拉起来，并做健康检查
#
#  用法：
#    bash setup.sh            # 完整部署（安装 APK + 拉起引擎 + 自检）
#    bash setup.sh check      # 只做自检，不改动任何东西
#    bash setup.sh fix        # 只修复掉线的部分
# ============================================================
set -u

APK=/root/padkeymap/PadKeyMap.apk
PKG=com.dsh.padkeymap
IME=$PKG/.PadKeyMapIme
A11Y="com.lenovo.penservice/.service.ViewEventService:com.lenovo.styluspen/.services.EventService:$PKG/$PKG.RemapService:com.netease.uuremote/com.remote.provider.service.UURemoteAccessibilityService"
find_shizuku_lib() {
  local base
  base=$(adb shell pm path moe.shizuku.privileged.api 2>/dev/null | tr -d '\r' | head -1 | sed 's|^package:||')
  [ -z "$base" ] && return 1
  local lib="${base%/base.apk}/lib/arm64/libshizuku.so"
  adb shell "ls '$lib'" >/dev/null 2>&1 && { echo "$lib"; return 0; }
  return 1
}
SHIZUKU_LIB=$(find_shizuku_lib 2>/dev/null || true)

MODE="${1:-all}"

red()   { printf '\033[31m%s\033[0m\n' "$*"; }
green() { printf '\033[32m%s\033[0m\n' "$*"; }
yellow(){ printf '\033[33m%s\033[0m\n' "$*"; }
bold()  { printf '\033[1m%s\033[0m\n' "$*"; }

need_device() {
  if ! adb get-state >/dev/null 2>&1; then
    red "✗ 没有检测到设备。请确认平板已用 USB 连到这台机器，并已授权 USB 调试。"
    exit 1
  fi
}

# ---------- 各部件状态 ----------
st_shizuku()   { [ -n "$(adb shell pidof shizuku_server 2>/dev/null | tr -d '\r')" ]; }
st_daemon()    { [ -n "$(adb shell pidof padkeymapd 2>/dev/null | tr -d '\r')" ]; }
st_grabbed()   { local n; n=$(adb shell "ls -l /proc/\$(pidof padkeymapd)/fd 2>/dev/null | grep -oE '/dev/input/event[0-9]+'" 2>/dev/null | sort -u | wc -l); [ "${n:-0}" -ge 2 ]; }
st_ime()       { [ "$(adb shell settings get secure default_input_method 2>/dev/null | tr -d '\r')" = "$IME" ]; }
st_a11y_self() { adb shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r' | grep -q "com.dsh.padkeymap/com.dsh.padkeymap.RemapService"; }
st_a11y_uu()   { adb shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r' | grep -q "UURemoteAccessibilityService"; }
st_channel() {
  # 实际注入一次语言切换键，看有没有走通道（比翻日志可靠）
  adb logcat -c >/dev/null 2>&1
  adb shell 'am broadcast -a com.dsh.padkeymap.DAEMON_CMD --es cmd "Z 240 c0390" -f 0x01000000' >/dev/null 2>&1
  sleep 2.5
  # 三条通道任意一条走通都算正常：WebView 直投 / IME 桥接 / uinput 注入
  adb logcat -d -s PadKeyMap 2>/dev/null | grep -qE "WebView 直投|IME 桥接发送|uinput 注入"
}
st_nodpad()    { ! adb shell 'dumpsys input 2>/dev/null' | grep -A6 'PadKeyMap Virtual' | grep -q 'DPAD'; }

# ---------- 修复动作 ----------
fix_shizuku() {
  [ -z "${SHIZUKU_LIB:-}" ] && SHIZUKU_LIB=$(find_shizuku_lib 2>/dev/null || true)
  [ -z "$SHIZUKU_LIB" ] && { red "  ✗ 找不到 libshizuku.so，请确认 Shizuku App 已安装"; return 1; }
  adb shell "$SHIZUKU_LIB" >/dev/null 2>&1
  sleep 4
  st_shizuku && green "  ✓ Shizuku 已启动" || red "  ✗ Shizuku 启动失败"
}
fix_ime()      { adb shell ime enable "$IME" >/dev/null 2>&1; adb shell ime set "$IME" >/dev/null 2>&1; sleep 2; }
fix_a11y()     { adb shell settings put secure enabled_accessibility_services "$A11Y" >/dev/null 2>&1; adb shell settings put secure accessibility_enabled 1 >/dev/null 2>&1; sleep 2; }
fix_app()      { adb shell am force-stop $PKG >/dev/null 2>&1; sleep 2; adb shell am start -n $PKG/.MainActivity >/dev/null 2>&1; sleep 9; }

install_apk() {
  bold "▸ 安装 APK"
  adb install -r "$APK" 2>&1 | tail -1
  sleep 2
}

# ---------- 自检 ----------
check() {
  bold "════════ PadKeyMap 健康检查 ════════"
  local ok=0 bad=0
  report() { # $1=名称 $2=状态(0好/1坏) $3=修复建议
    if [ "$2" -eq 0 ]; then green "  ✓ $1"; ok=$((ok+1));
    else red "  ✗ $1"; yellow "      → $3"; bad=$((bad+1)); fi
  }
  st_shizuku   && report "Shizuku server 运行中" 0 "" || report "Shizuku server 运行中" 1 "运行 fix：bash setup.sh fix"
  st_daemon    && report "padkeymapd 引擎运行中" 0 "" || report "padkeymapd 引擎运行中" 1 "App 需在前台；bash setup.sh fix"
  st_grabbed   && report "键盘已独占（主键盘 + 功能键行）" 0 "" || report "键盘已独占（主键盘 + 功能键行）" 1 "引擎未抓到键盘，检查 Shizuku 授权"
  st_nodpad    && report "虚拟键盘无 DPAD（外部 App 才能收到按键）" 0 "" || report "虚拟键盘无 DPAD（外部 App 才能收到按键）" 1 "重装 APK"
  st_ime       && report "输入法 = PadKeyMapIme（IME 桥接前提）" 0 "" || report "输入法 = PadKeyMapIme（IME 桥接前提）" 1 "bash setup.sh fix"
  st_a11y_self && report "本 App 无障碍服务已启用" 0 "" || report "本 App 无障碍服务已启用" 1 "bash setup.sh fix"
  st_a11y_uu   && report "UU远程「键盘外设」无障碍服务已启用" 0 "" || report "UU远程「键盘外设」无障碍服务已启用" 1 "bash setup.sh fix ★UU远程 收到 Win 的关键"
  st_channel   && report "语言切换键 → Meta 链路通畅（WebView/IME/uinput 任一）" 0 "" || report "语言切换键 → Meta 链路通畅" 1 "bash setup.sh fix"
  echo
  if [ "$bad" -eq 0 ]; then green "  全部正常（$ok 项）—— 语言切换键 → Win 可用"; else yellow "  $bad 项异常，$ok 项正常 —— 运行 bash setup.sh fix 修复"; fi
  return "$bad"
}

fix_all() {
  bold "▸ 修复"
  st_shizuku   || fix_shizuku
  fix_ime;      st_ime       && green "  ✓ 输入法已设为 PadKeyMapIme"       || red "  ✗ 输入法设置失败"
  fix_a11y;     st_a11y_uu   && green "  ✓ 无障碍服务已重设（含 UU远程键盘外设）" || red "  ✗ 无障碍设置失败"
  st_daemon    || fix_app
  echo
}

# ---------- 主流程 ----------
need_device

case "$MODE" in
  check)
    check; exit $?
    ;;
  fix)
    fix_all
    sleep 3
    check; exit $?
    ;;
  *)
    install_apk
    fix_shizuku
    fix_app
    fix_ime
    fix_a11y
    sleep 3
    echo
    check; exit $?
    ;;
esac
