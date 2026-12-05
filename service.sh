#!/system/bin/sh

set -u
MODDIR=${0%/*}
PRESENT=/sys/class/oplus_wireless/pencil/present
BLE_MAC=/sys/class/oplus_wireless/pencil/ble_mac_addr
PEN_MODE=/proc/touchpanel/pencil_connected

project=$(getprop ro.boot.prjname)
case "$project" in
    24924|24926) ;;
    *) exit 0 ;;
esac
hyperos_version=$(getprop ro.mi.os.version.name)
if [ -z "$hyperos_version" ]; then
    hyperos_version=$(getprop ro.build.version.incremental)
fi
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
[ -r "$PRESENT" ] && [ -w "$PEN_MODE" ] || exit 1

tmpdir=$(mktemp -d /data/local/tmp/oppo-pad4pro-pencil.XXXXXX) || exit 1
marker="$tmpdir/run"
marker_new="$tmpdir/run.new"
ready="$tmpdir/ready"
jar="$tmpdir/pencil-bond.jar"
helper=
helper_target=
helper_address=
address=
reported=
restore_mode=
scan_enabled=0
next_connect=0
battery_pending=0
battery_marker=

switch_mode() {
    result=$(service call SurfaceFlinger 1035 i32 "$1") || return 1
    [ "$result" = 'Result: Parcel(NULL)' ]
}

restore_display() {
    [ -n "$restore_mode" ] || return 0
    if switch_mode "$restore_mode"; then
        log -t OppoPencilFix "Restored SurfaceFlinger mode $restore_mode"
        restore_mode=
    fi
}

release_pen() {
    if [ "$scan_enabled" = 1 ]; then
        if printf '0\n' > "$PEN_MODE"; then
            scan_enabled=0
        fi
    fi
    restore_display
}

stop_helper() {
    rm -f "$marker"
    reported=
    if [ -n "$helper" ]; then
        wait "$helper" || :
        helper=
    fi
    helper_target=
    helper_address=
}

cleanup() {
    if [ -n "$battery_marker" ]; then rm -f "$battery_marker"; fi
    release_pen
    stop_helper
    rm -f "$jar" "$marker_new" "$ready"
    rmdir "$tmpdir"
}
trap cleanup EXIT
trap 'exit 0' TERM INT HUP

report_dock_state() {
    [ "$docked" = 0 ] || [ "$docked" = 1 ] || return 1
    printf '%s\n' "$docked" > "$marker_new" &&
        chmod 0644 "$marker_new" &&
        restorecon "$marker_new" &&
        mv -f "$marker_new" "$marker" || return 1
    reported=$docked
}

read_ble_address() {
    hex=$(sed -n 's/^0x\([[:xdigit:]]\{1,12\}\)_.*/\1/p' "$BLE_MAC" 2>/dev/null)
    case "$hex" in
        *[1-9a-fA-F]*) printf '%s\n' "$hex" ;;
    esac
}

notify_docked_battery() {
    case "$docked" in
        0)
            if [ -n "$battery_marker" ]; then rm -f "$battery_marker"; fi
            battery_marker=
            battery_pending=1
            ;;
        1)
            [ "$battery_pending" = 1 ] && [ -n "$dock_address" ] || return 0
            battery_marker=$(mktemp "$tmpdir/battery.XXXXXX") || return 1
            if ! chmod 0644 "$battery_marker" || ! restorecon "$battery_marker"; then
                rm -f "$battery_marker"
                battery_marker=
                return 1
            fi
            battery_pending=0
            su -Z u:r:shell:s0 2000 -c "CLASSPATH=$jar exec app_process /system/bin PencilBond battery-toast $battery_marker $dock_address" \
                2>&1 | while IFS= read -r line; do log -t OppoPencilBattery "$line"; done &
            ;;
    esac
}

cp "$MODDIR/pencil-bond.jar" "$jar" || exit 1
printf '0\n' > "$ready" && chown 2000:2000 "$ready" &&
    chmod 0711 "$tmpdir" && chmod 0644 "$jar" "$ready" && restorecon -R "$tmpdir" || exit 1

while [ ! -e "$MODDIR/disable" ] && [ ! -e "$MODDIR/remove" ]; do
    oppo_hid=0
    oneplus_hid=0
    for file in /sys/class/input/input*/name; do
        read -r device 2>/dev/null < "$file" || continue
        case "$device" in
            'OPPO Pencil 2') oppo_hid=1 ;;
            'OnePlus Pencil Pro Mouse'|'OnePlus Pencil Pro Keyboard') oneplus_hid=1 ;;
        esac
    done
    read -r docked < "$PRESENT" || docked=unknown
    dock_address=
    if [ "$docked" = 1 ]; then dock_address=$(read_ble_address); fi
    notify_docked_battery || :
    target=
    if [ "$oppo_hid" = 1 ]; then
        target=oppo
    elif [ "$project" = 24926 ]; then
        if [ "$docked" = 1 ]; then
            if [ -n "$dock_address" ]; then address=$dock_address; fi
        elif [ -z "$address" ]; then
            address=$(read_ble_address)
        fi
        if [ -n "$address" ] || [ "$oneplus_hid" = 1 ]; then
            target=oneplus
        fi
    fi

    if [ "$docked" != 0 ] && [ "$docked" != 1 ]; then target=; fi
    if [ -n "$helper" ] && { [ "$target" != "$helper_target" ] ||
        { [ "$target" = oneplus ] && [ "$address" != "$helper_address" ]; }; }; then
        release_pen
        stop_helper
        next_connect=0
    fi
    if [ -n "$helper" ] && ! kill -0 "$helper" 2>/dev/null; then
        stop_helper
    fi
    if [ -n "$helper" ] && [ "$docked" != "$reported" ]; then
        if ! report_dock_state; then
            release_pen
            stop_helper
        fi
    fi

    pen_mode=
    case "$target:$docked" in
        oppo:0) pen_mode=5 ;;
        oneplus:0)
            if [ "$oneplus_hid" = 1 ] && [ -n "$helper" ] && [ "$reported" = 0 ] &&
                read -r ble_ready < "$ready" && [ "$ble_ready" = 1 ]; then
                pen_mode=2
            fi
            ;;
    esac
    if [ -n "$pen_mode" ]; then
        active=$(cmd display get-active-mode 0)
        case "$active" in
            *'120.00 Hz'*)
                if [ "$scan_enabled" = 0 ] && printf '%s\n' "$pen_mode" > "$PEN_MODE"; then
                    scan_enabled=1
                    log -t OppoPencilFix "Enabled touch panel pen mode $pen_mode"
                fi
                ;;
            *)
                current=$restore_mode
                if [ -z "$current" ]; then
                    current=$(dumpsys SurfaceFlinger | sed -n 's/^[[:space:]]*activeMode={id=\([0-9][0-9]*\),.*$/\1/p' | head -n 1)
                fi
                if [ -n "$current" ] && switch_mode 0; then
                    restore_mode=$current
                    log -t OppoPencilFix 'Requested 120 Hz for the pencil'
                fi
                ;;
        esac
    else
        release_pen
    fi

    command=
    case "$target:$docked" in
        oppo:0) [ "$scan_enabled" = 0 ] || command="serve $marker" ;;
        oneplus:0|oneplus:1) command="serve-oneplus $marker $ready ${address:--}" ;;
    esac
    [ -n "$target" ] || next_connect=0
    read -r uptime unused < /proc/uptime
    now=${uptime%%.*}
    if [ -n "$command" ] && [ -z "$helper" ] && [ "$now" -ge "$next_connect" ] &&
        printf '0\n' > "$ready" && report_dock_state; then
        su -Z u:r:shell:s0 2000 -c "CLASSPATH=$jar exec app_process /system/bin PencilBond $command" \
            2>&1 | while IFS= read -r line; do log -t OppoPencilBle "$line"; done &
        helper=$!
        helper_target=$target
        helper_address=$address
        next_connect=$((now + 15))
    fi
    if [ "$target" = oneplus ] && [ "$scan_enabled" = 0 ]; then
        sleep 0.2
    else
        sleep 2
    fi
done
