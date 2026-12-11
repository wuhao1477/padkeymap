#!/usr/bin/env bash
# ============================================================
#  PadKeyMap 一键部署 / 自检脚本
#  用途：把「语言切换键 → Win 键」这套链路一键拉起来，并做健康检查
#
#  用法：
#    bash setup.sh                      # 完整部署（安装 APK + 授权 + 拉起引擎 + 自检）
#    bash setup.sh check                # 只做自检，不改动任何东西
#    bash setup.sh fix                  # 只修复掉线的部分
#    bash setup.sh --wifi [check|fix]   # 优先扫描局域网无线调试设备（mDNS）并连接
#    bash setup.sh -s <serial> [mode]   # 指定多设备中的某一台（也可设 ADB_SERIAL）
# ============================================================
set -u

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APK="$ROOT/PadKeyMap.apk"
PKG="com.dsh.padkeymap"
IME="$PKG/.PadKeyMapIme"
OUR_A11Y="$PKG/$PKG.RemapService"
UU_PKG="com.netease.uuremote"
UU_A11Y="com.netease.uuremote/com.remote.provider.service.UURemoteAccessibilityService"

SERIAL="${ADB_SERIAL:-}"
TRY_WIFI=0
MODE="all"

usage() {
  cat <<EOF
用法: bash setup.sh [选项] [all|check|fix]

选项:
  -s <serial>   指定 ADB 设备序列号（默认读取环境变量 ADB_SERIAL）
  --wifi        扫描局域网无线调试设备（adb mdns services）并自动连接
  -h, --help    显示帮助
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    -s|--serial)
      [ $# -lt 2 ] && { echo "✗ -s 需要提供设备序列号"; exit 1; }
      SERIAL="$2"; shift 2 ;;
    --wifi)
      TRY_WIFI=1; shift ;;
    check|fix|all)
      MODE="$1"; shift ;;
    -h|--help)
      usage; exit 0 ;;
    *)
      echo "✗ 未知参数：$1"; usage; exit 1 ;;
  esac
done

red()    { printf '\033[31m%s\033[0m\n' "$*"; }
green()  { printf '\033[32m%s\033[0m\n' "$*"; }
yellow() { printf '\033[33m%s\033[0m\n' "$*"; }
bold()   { printf '\033[1m%s\033[0m\n' "$*"; }

adb_cmd() {
  if [ -n "$SERIAL" ]; then
    adb -s "$SERIAL" "$@"
  else
    adb "$@"
  fi
}

discover_wifi() {
  bold "▸ 扫描局域网无线调试设备（adb mdns services）"
  adb start-server >/dev/null 2>&1 || true
  local out addrs addr connected=0
  out=$(adb mdns services 2>/dev/null || true)
  addrs=$(printf '%s\n' "$out" | grep -E '_adb-tls-connect\._tcp|_adb\._tcp' \
    | grep -oE '[0-9]{1,3}(\.[0-9]{1,3}){3}:[0-9]{2,5}' | sort -u || true)
  if [ -z "$addrs" ]; then
    yellow "  ! 未发现局域网无线调试服务（请确认设备与本机同局域网且已开启「无线调试」）"
    return 1
  fi
  for addr in $addrs; do
    echo "  尝试连接 $addr …"
    if adb connect "$addr" 2>&1 | grep -qiE 'connected|already connected'; then
      green "  ✓ 已连接 $addr"
      [ -z "$SERIAL" ] && SERIAL="$addr"
      connected=1
    fi
  done
  [ "$connected" -eq 1 ]
}

need_device() {
  if [ "$TRY_WIFI" -eq 1 ]; then
    discover_wifi || true
  fi

  if [ -z "$SERIAL" ]; then
    local ready_list count
    ready_list=$(adb devices 2>/dev/null | awk 'NR>1 && $2=="device" {print $1}')
    count=$(printf '%s\n' "$ready_list" | sed '/^$/d' | wc -l)
    if [ "$count" -eq 0 ] && [ "$TRY_WIFI" -eq 0 ]; then
      yellow "未检测到 USB 设备，尝试自动发现局域网无线调试…"
      discover_wifi || true
      ready_list=$(adb devices 2>/dev/null | awk 'NR>1 && $2=="device" {print $1}')
      count=$(printf '%s\n' "$ready_list" | sed '/^$/d' | wc -l)
    fi
    if [ "$count" -gt 1 ]; then
      red "✗ 检测到多台 ADB 设备，请使用 -s <serial> 指定："
      adb devices -l
      exit 1
    elif [ "$count" -eq 1 ]; then
      SERIAL=$(printf '%s\n' "$ready_list" | head -1)
    fi
  fi

  if ! adb_cmd get-state >/dev/null 2>&1; then
    red "✗ 没有检测到可用设备。请用 USB 连接并授权调试，或开启无线调试后执行 bash setup.sh --wifi"
    exit 1
  fi
}

find_shizuku_lib() {
  local base
  base=$(adb_cmd shell pm path moe.shizuku.privileged.api 2>/dev/null | tr -d '\r' | head -1 | sed 's|^package:||')
  [ -z "$base" ] && return 1
  local lib="${base%/base.apk}/lib/arm64/libshizuku.so"
  adb_cmd shell "ls '$lib'" >/dev/null 2>&1 && { echo "$lib"; return 0; }
  return 1
}

# ---------- 各部件状态 ----------
st_shizuku()     { [ -n "$(adb_cmd shell pidof shizuku_server 2>/dev/null | tr -d '\r')" ]; }
st_daemon()      { [ -n "$(adb_cmd shell pidof padkeymapd 2>/dev/null | tr -d '\r')" ]; }
st_grabbed()     { local n; n=$(adb_cmd shell "ls -l /proc/\$(pidof padkeymapd)/fd 2>/dev/null | grep -oE '/dev/input/event[0-9]+'" 2>/dev/null | sort -u | wc -l); [ "${n:-0}" -ge 1 ]; }
st_ime()         { [ "$(adb_cmd shell settings get secure default_input_method 2>/dev/null | tr -d '\r')" = "$IME" ]; }
st_secure_perm() { adb_cmd shell dumpsys package "$PKG" 2>/dev/null | tr -d '\r' | grep -q "android.permission.WRITE_SECURE_SETTINGS: granted=true"; }
st_uu_installed(){ adb_cmd shell pm path "$UU_PKG" 2>/dev/null | grep -q "^package:"; }
st_a11y_self()   { adb_cmd shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r' | grep -qE "com\.dsh\.padkeymap/(com\.dsh\.padkeymap)?\.RemapService"; }
st_a11y_uu()     { adb_cmd shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r' | grep -q "UURemoteAccessibilityService"; }
st_channel() {
  # 实际注入一次语言切换键，看有没有走通道（比翻日志可靠）
  adb_cmd logcat -c >/dev/null 2>&1
  adb_cmd shell 'am broadcast -a com.dsh.padkeymap.DAEMON_CMD --es cmd "Z 240 c0390" -f 0x01000000' >/dev/null 2>&1
  sleep 2.5
  adb_cmd logcat -d -s PadKeyMap 2>/dev/null | grep -qE "WebView 直投|IME 桥接发送|uinput 注入"
}
st_nodpad() { ! adb_cmd shell 'dumpsys input 2>/dev/null' | grep -A6 'PadKeyMap Virtual' | grep -q 'DPAD'; }

# ---------- 增量合并无障碍服务列表（绝不覆盖设备已有服务） ----------
merge_colon_item() {
  local cur="$1" item="$2"
  if [ -z "$cur" ] || [ "$cur" = "null" ]; then
    echo "$item"
  elif printf '%s' ":$cur:" | grep -Fq ":$item:"; then
    echo "$cur"
  else
    echo "$cur:$item"
  fi
}

# ---------- 修复动作 ----------
fix_shizuku() {
  local lib
  lib=$(find_shizuku_lib 2>/dev/null || true)
  [ -z "$lib" ] && { red "  ✗ 找不到 libshizuku.so，请确认 Shizuku App 已安装"; return 1; }
  adb_cmd shell "$lib" >/dev/null 2>&1
  sleep 4
  st_shizuku && green "  ✓ Shizuku 已启动" || red "  ✗ Shizuku 启动失败"
}

fix_perm() {
  adb_cmd shell pm grant "$PKG" android.permission.WRITE_SECURE_SETTINGS >/dev/null 2>&1 || true
}

fix_ime() {
  adb_cmd shell ime enable "$IME" >/dev/null 2>&1
  adb_cmd shell ime set "$IME" >/dev/null 2>&1
  sleep 1.5
}

fix_a11y() {
  local cur merged
  cur=$(adb_cmd shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r')
  merged=$(merge_colon_item "$cur" "$OUR_A11Y")
  if st_uu_installed; then
    merged=$(merge_colon_item "$merged" "$UU_A11Y")
  fi
  adb_cmd shell settings put secure enabled_accessibility_services "$merged" >/dev/null 2>&1
  adb_cmd shell settings put secure accessibility_enabled 1 >/dev/null 2>&1
  sleep 1.5
}

fix_app() {
  adb_cmd shell am force-stop "$PKG" >/dev/null 2>&1
  sleep 1.5
  adb_cmd shell am start -n "$PKG/.MainActivity" >/dev/null 2>&1
  sleep 6
}

install_apk() {
  if [ ! -f "$APK" ]; then
    red "✗ 找不到 $APK，请先执行 bash build.sh 构建"
    exit 1
  fi
  bold "▸ 安装 APK（$APK）"
  adb_cmd install -r "$APK" 2>&1 | tail -1
  sleep 2
}

# ---------- 自检 ----------
check() {
  bold "════════ PadKeyMap 健康检查（设备：$SERIAL）════════"
  local ok=0 bad=0
  report() { # $1=名称 $2=状态(0好/1坏) $3=修复建议
    if [ "$2" -eq 0 ]; then green "  ✓ $1"; ok=$((ok+1));
    else red "  ✗ $1"; yellow "      → $3"; bad=$((bad+1)); fi
  }
  st_shizuku     && report "Shizuku server 运行中" 0 "" || report "Shizuku server 运行中" 1 "运行 fix：bash setup.sh fix（若用 Root 模式可忽略）"
  st_secure_perm && report "WRITE_SECURE_SETTINGS 已授予（重启永久保留）" 0 "" || report "WRITE_SECURE_SETTINGS 已授予" 1 "bash setup.sh fix"
  st_daemon      && report "padkeymapd 引擎运行中" 0 "" || report "padkeymapd 引擎运行中" 1 "App 需启用总开关；bash setup.sh fix"
  st_grabbed     && report "键盘已独占（evdev 节点已打开）" 0 "" || report "键盘已独占（evdev 节点已打开）" 1 "引擎未抓到键盘，检查外接键盘连接与授权"
  st_nodpad      && report "虚拟键盘无 DPAD（外部 App 才能收到按键）" 0 "" || report "虚拟键盘无 DPAD（外部 App 才能收到按键）" 1 "重装 APK"
  st_ime         && report "输入法 = PadKeyMapIme（IME 桥接前提）" 0 "" || report "输入法 = PadKeyMapIme（IME 桥接前提）" 1 "bash setup.sh fix"
  st_a11y_self   && report "本 App 无障碍服务已启用" 0 "" || report "本 App 无障碍服务已启用" 1 "bash setup.sh fix"
  if st_uu_installed; then
    st_a11y_uu   && report "UU远程「键盘外设」无障碍服务已启用" 0 "" || report "UU远程「键盘外设」无障碍服务已启用" 1 "bash setup.sh fix ★UU远程 收到 Win 的关键"
  else
    yellow "  - 未安装 UU远程，跳过 UU远程无障碍检查"
  fi
  st_channel     && report "语言切换键 → Meta 链路通畅（WebView/IME/uinput 任一）" 0 "" || report "语言切换键 → Meta 链路通畅" 1 "bash setup.sh fix"
  echo
  if [ "$bad" -eq 0 ]; then green "  全部正常（$ok 项）—— 语言切换键 → Win 可用"; else yellow "  $bad 项异常，$ok 项正常 —— 运行 bash setup.sh fix 修复"; fi
  return "$bad"
}

fix_all() {
  bold "▸ 修复（设备：$SERIAL）"
  st_shizuku || fix_shizuku
  fix_perm;  st_secure_perm && green "  ✓ 已授予 WRITE_SECURE_SETTINGS" || yellow "  ! WRITE_SECURE_SETTINGS 授予失败（将回落 shell 配置）"
  fix_ime;   st_ime         && green "  ✓ 输入法已设为 PadKeyMapIme" || red "  ✗ 输入法设置失败"
  fix_a11y;  st_a11y_self   && green "  ✓ 无障碍服务已增量更新（保留原有服务）" || red "  ✗ 无障碍设置失败"
  st_daemon  || fix_app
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
    fix_perm
    fix_shizuku
    fix_ime
    fix_a11y
    fix_app
    sleep 3
    echo
    check; exit $?
    ;;
esac
