#!/system/bin/sh
# OPPO / OnePlus Pencil fix for HyperOS on OnePlus Pad 2 Pro (piano)
# 修复点：
#   1. 笔名不再写死 "OnePlus Pencil Pro Mouse/Keyboard"，任何名字含 Pencil 的 HID 都接受
#   2. 固件族按 "4d45" 统一识别（本机笔返回可打印字符串 "4D45.04.00.0B"，旧版按原始字节比对必然失败）
#   3. 每次 GATT 连上就补发 ENABLE_PENCIL，不再依赖 dock->undock 那一次跳变
#   4. present / tx_current 读不到或不可信时，用 "笔是否还在 BLE 链路上" 兜底判 dock 状态
#   5. 固件族 4d4503 -> 面板笔模式 2，其余（4d4504 / OPPO Pencil 2 / OnePlus Pencil）-> 5

set -u

MODDIR=${MODDIR:-}
[ -n "$MODDIR" ] || MODDIR=${0%/*}
[ -f "$MODDIR/module.prop" ] || MODDIR=/data/adb/modules/oppo_pad4pro_pencil

PRESENT=/sys/class/oplus_wireless/pencil/present
TX_CURRENT=/sys/class/oplus_wireless/pencil/tx_current
PEN_MODE=/proc/touchpanel/pencil_connected
INPUTS=/proc/bus/input/devices
STATE=/data/local/tmp/oppo_pencil_fix
LOG=$STATE/service.log

project=$(getprop ro.boot.prjname)
case "$project" in
    24924|24926) ;;
    *) exit 0 ;;
esac
hyperos_version=$(getprop ro.mi.os.version.name)
[ -n "$hyperos_version" ] || hyperos_version=$(getprop ro.build.version.incremental)
case "$hyperos_version" in
    OS[0-9]*.[0-9]*) hyperos_version=${hyperos_version#OS} ;;
    *) exit 0 ;;
esac
hyperos_major=${hyperos_version%%.*}
hyperos_minor=${hyperos_version#*.}
hyperos_minor=${hyperos_minor%%.*}
case "$hyperos_major$hyperos_minor" in
    *[!0-9]*) exit 0 ;;
esac
[ "$hyperos_major" -ge 4 ] 2>/dev/null || exit 0

while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 2; done

mkdir -p "$STATE" 2>/dev/null || exit 1
chmod 0755 "$STATE" 2>/dev/null
log_line() {
    printf '%s %s\n' "$(date '+%m-%d %H:%M:%S')" "$*" >> "$LOG"
}
klog() {
    log -t OppoPencilFix "$*" 2>/dev/null
    log_line "$*"
}
trim_log() {
    if [ -f "$LOG" ] && [ "$(wc -c < "$LOG" 2>/dev/null || echo 0)" -gt 131072 ]; then
        mv -f "$LOG" "$LOG.old"
    fi
}

marker=$STATE/dock
ready=$STATE/ready
status=$STATE/status
jar=/data/local/tmp/pencil-bond.jar

cp -f "$MODDIR/pencil-bond.jar" "$jar" || exit 1
chmod 0644 "$jar"
printf '0\n' > "$ready"
chown 2000:2000 "$ready" 2>/dev/null
chmod 0644 "$ready"
printf '0\n' > "$marker"
chmod 0644 "$marker"

helper=
helper_command=
helper_address=
restore_mode=
scan_enabled=0
pen_mode=
next_connect=0
docked=0
dock_hits=0
undock_hits=0

switch_mode() {
    result=$(service call SurfaceFlinger 1035 i32 "$1" 2>/dev/null) || return 1
    [ "$result" = 'Result: Parcel(NULL)' ]
}

# /proc/bus/input/devices 里名字含 Pencil 的设备的 BLE 地址
pen_address() {
    awk 'BEGIN { RS = ""; FS = "\n" }
         {
             hit = 0; addr = ""
             for (i = 1; i <= NF; i++) {
                 if ($i ~ /^N: Name=/) { if (tolower($i) ~ /pencil/) hit = 1 }
                 if ($i ~ /^U: Uniq=/) { addr = $i; sub(/^U: Uniq=/, "", addr) }
             }
             if (hit && addr != "") { print addr; exit }
         }' "$INPUTS" 2>/dev/null
}

cleanup() {
    if [ "$scan_enabled" = 1 ]; then printf '0\n' > "$PEN_MODE" 2>/dev/null; fi
    if [ -n "$restore_mode" ]; then switch_mode "$restore_mode"; fi
    rm -f "$marker" "$ready" "$jar"
}
trap cleanup EXIT
trap 'exit 0' TERM INT HUP

klog "start project=$project hyperos=$hyperos_version present=$(cat "$PRESENT" 2>/dev/null)"

while [ ! -e "$MODDIR/disable" ] && [ ! -e "$MODDIR/remove" ]; do
    trim_log

    address=$(pen_address)

    # ---- 笔型：OPPO Pencil 2 仍走原来的 present 判据 ----
    oppo_hid=0
    for file in /sys/class/input/input*/name; do
        read -r device 2>/dev/null < "$file" || continue
        if [ "$device" = 'OPPO Pencil 2' ]; then
            oppo_hid=1
            break
        fi
    done

    # ---- dock 状态 ----
    if [ "$oppo_hid" = 1 ]; then
        # OPPO Pad 4 Pro + OPPO Pencil 2：原机这颗 CPS8601 是正常的，沿用 present
        read -r docked < "$PRESENT" 2>/dev/null || docked=0
        case "$docked" in
            0|1) ;;
            *) docked=0 ;;
        esac
        dock_hits=0
        undock_hits=0
    else
        # OnePlus 笔：这颗 CPS8601 在移植包上 i2c 一直报错（present 会在 0/1 之间抖、tx_current 会在 -1/0/正数之间跳），
        # 实测：写字时 present 同时出现 0 和 1，tx_current 全为 -1/0。拿它判 dock 会把笔模式中途关掉。
        # 结论：只用「笔的 HID/BLE 还在不在」当判据 —— 笔连着就视为在使用，断开 5 个循环（约 10s）才算入座。
        if [ -n "$address" ]; then
            dock_hits=0
            undock_hits=$((undock_hits + 1))
        else
            undock_hits=0
            dock_hits=$((dock_hits + 1))
        fi
        if [ "$dock_hits" -ge 5 ]; then
            docked=1
        elif [ "$undock_hits" -ge 1 ]; then
            docked=0
        fi
    fi

    # ---- 固件族 -> 面板笔模式 ----
    fw=
    if [ -r "$ready" ]; then
        read -r ready_flag fw < "$ready" 2>/dev/null || :
    fi
    case "$fw" in
        4d4503*) want_mode=2 ;;
        *) want_mode=5 ;;
    esac

    # ---- 120Hz + 面板笔模式 ----
    if [ "$docked" = 0 ] && { [ "$oppo_hid" = 1 ] || [ -n "$address" ]; }; then
        active=$(cmd display get-active-mode 0 2>/dev/null)
        case "$active" in
            *'120.00 Hz'*)
                cur=$(cat "$PEN_MODE" 2>/dev/null)
                if [ "$scan_enabled" = 0 ] || [ "$pen_mode" != "$want_mode" ] ||
                    [ -z "$cur" ] || [ "$cur" = 0 ]; then
                    if printf '%s\n' "$want_mode" > "$PEN_MODE"; then
                        scan_enabled=1
                        pen_mode=$want_mode
                        klog "pen mode $want_mode on (fw=${fw:-unknown} address=$address)"
                    fi
                fi
                ;;
            *)
                if [ -z "$restore_mode" ]; then
                    restore_mode=$(dumpsys SurfaceFlinger 2>/dev/null |
                        sed -n 's/^[[:space:]]*activeMode={id=\([0-9][0-9]*\),.*$/\1/p' | head -n 1)
                fi
                if switch_mode 0; then
                    klog "requested 120Hz for the pencil (was $restore_mode)"
                fi
                ;;
        esac
    else
        if [ "$scan_enabled" = 1 ]; then
            printf '0\n' > "$PEN_MODE" && scan_enabled=0 && pen_mode=
            klog "pen mode off (docked=$docked address=${address:-none})"
        fi
        if [ -n "$restore_mode" ]; then
            if switch_mode "$restore_mode"; then
                klog "restored display mode $restore_mode"
                restore_mode=
            fi
        fi
    fi

    # ---- 同步 dock 状态给 Java 侧 ----
    printf '%s\n' "$docked" > "$marker.new" 2>/dev/null &&
        mv -f "$marker.new" "$marker" 2>/dev/null
    printf 'docked=%s address=%s fw=%s mode=%s scan=%s present=%s penread=%s\n' \
        "$docked" "${address:-none}" "${fw:-unknown}" "${pen_mode:-none}" "$scan_enabled" \
        "$(cat "$PRESENT" 2>/dev/null)" "$(cat "$PEN_MODE" 2>/dev/null)" > "$status"

    # ---- 维护 GATT 常驻进程 ----
    now=$(awk '{ print int($1) }' /proc/uptime 2>/dev/null || echo 0)
    helper_cmd=
    if [ "$oppo_hid" = 1 ]; then
        # OPPO Pencil 2 只需要面板笔模式开着时保持链接（与原逻辑一致）
        if [ "$scan_enabled" = 1 ]; then
            helper_cmd="serve $marker"
        fi
    elif [ -n "$address" ]; then
        helper_cmd="serve-oneplus $marker $ready $address"
    fi

    if [ -n "$helper" ] && { ! kill -0 "$helper" 2>/dev/null ||
        [ "$helper_cmd" != "$helper_command" ] || [ "$address" != "$helper_address" ]; }; then
        kill "$helper" 2>/dev/null
        helper=
        helper_command=
        helper_address=
        next_connect=$((now + 5))
    fi

    if [ -n "$helper_cmd" ] && [ -z "$helper" ] && [ "$now" -ge "$next_connect" ]; then
        printf '0\n' > "$ready"
        chown 2000:2000 "$ready" 2>/dev/null
        (
            su -Z u:r:shell:s0 2000 -c "CLASSPATH=$jar exec app_process /system/bin PencilBond $helper_cmd" 2>&1 |
                while IFS= read -r line; do klog "helper: $line"; done
        ) &
        helper=$!
        helper_command=$helper_cmd
        helper_address=$address
        klog "helper start: $helper_cmd"
    elif [ -z "$helper_cmd" ]; then
        if [ -n "$helper" ]; then
            kill "$helper" 2>/dev/null
            helper=
            helper_command=
            helper_address=
        fi
        printf '0\n' > "$ready"
    fi

    sleep 2
done
