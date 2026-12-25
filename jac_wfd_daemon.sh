#!/system/bin/sh
trap '' HUP

SOCK="/data/misc/wifi/sockets"
LOG="/data/local/tmp/jac_wfd_daemon.log"
PIDFILE="/data/local/tmp/jac_wfd_daemon.pid"
ACCEPT_PIDFILE="/data/local/tmp/jac_wfd_accept.pid"
FLAG="/data/local/tmp/jac_wfd_enabled"

if [ -f "$ACCEPT_PIDFILE" ]; then
    OLD_APID=$(cat "$ACCEPT_PIDFILE" 2>/dev/null)
    if [ -n "$OLD_APID" ]; then
        kill "$OLD_APID" 2>/dev/null
    fi
fi
if [ -f "$PIDFILE" ]; then
    OLD_PID=$(cat "$PIDFILE" 2>/dev/null)
    if [ -n "$OLD_PID" ] && [ "$OLD_PID" != "$$" ]; then
        kill "$OLD_PID" 2>/dev/null
    fi
fi
echo "$$" > "$PIDFILE"

echo "1" > "$FLAG"
chmod 666 "$FLAG"

log() {
    echo "[$(date '+%H:%M:%S')] $1" >> "$LOG"
}

is_enabled() {
    if [ ! -f "$FLAG" ]; then return 0; fi
    VAL=$(cat "$FLAG" 2>/dev/null)
    [ "$VAL" != "0" ]
}

# Safe p2p0-only reset + clear WPS PBC cache & old persistent groups (fixes mobile reconnect overlap)
flush_p2p() {
    killall rtk_wfd 2>/dev/null
    for iface in $(netcfg 2>/dev/null | awk '/^p2p-p2p0-/{print $1}'); do
        wpa_cli -p "$SOCK" -i p2p0 p2p_group_remove "$iface" >/dev/null 2>&1
    done
    wpa_cli -p "$SOCK" -i p2p0 p2p_group_remove p2p0 >/dev/null 2>&1
    wpa_cli -p "$SOCK" -i p2p0 wps_cancel >/dev/null 2>&1
    wpa_cli -p "$SOCK" -i p2p0 p2p_cancel >/dev/null 2>&1
    wpa_cli -p "$SOCK" -i p2p0 p2p_stop_find >/dev/null 2>&1
    wpa_cli -p "$SOCK" -i p2p0 p2p_flush >/dev/null 2>&1
    wpa_cli -p "$SOCK" -i p2p0 bss_flush 0 >/dev/null 2>&1
    wpa_cli -p "$SOCK" -i p2p0 set wifi_display 0 >/dev/null 2>&1
}

stop_wfd() {
    flush_p2p
    log "Mirroring PAUSED (toggled OFF from hub)"
}

arm_wfd() {
    flush_p2p
    wpa_cli -p "$SOCK" -i p2p0 set device_name JAC-55-TV >/dev/null 2>&1
    wpa_cli -p "$SOCK" -i p2p0 set wifi_display 1 >/dev/null 2>&1
    wpa_cli -p "$SOCK" -i p2p0 wfd_subelem_set 0 000600111c440032 >/dev/null 2>&1
    wpa_cli -p "$SOCK" -i p2p0 p2p_set listen_channel 6 >/dev/null 2>&1
    wpa_cli -p "$SOCK" -i p2p0 p2p_listen >/dev/null 2>&1
    log "Armed p2p0 as JAC-55-TV (WFD Sink Ch 6)"
}

# Click Android WifiP2pService's "Approve/Accept" dialog button (android:id/button1 = BUTTON_POSITIVE)
# Must go through WifiP2pService UI instead of wpa_cli p2p_connect, otherwise WifiP2pService
# sees "Unexpected group creation" and immediately tears down the P2P group.
auto_click_accept() {
    rm -f /data/local/tmp/p2p_ui.xml
    uiautomator dump /data/local/tmp/p2p_ui.xml >/dev/null 2>&1
    if [ ! -f /data/local/tmp/p2p_ui.xml ]; then
        return 1
    fi
    BOUNDS=$(busybox tr '<' '\n' < /data/local/tmp/p2p_ui.xml | busybox grep 'resource-id="android:id/button1"' | busybox sed -n 's/.*bounds="\[\([0-9]*\),\([0-9]*\)\]\[\([0-9]*\),\([0-9]*\)\]".*/\1 \2 \3 \4/p' | busybox head -n 1)
    if [ -z "$BOUNDS" ]; then
        BOUNDS=$(busybox tr '<' '\n' < /data/local/tmp/p2p_ui.xml | busybox grep 'class="android.widget.Button"' | busybox grep -iE 'Accept|Approve|OK|موافق|قبول' | busybox sed -n 's/.*bounds="\[\([0-9]*\),\([0-9]*\)\]\[\([0-9]*\),\([0-9]*\)\]".*/\1 \2 \3 \4/p' | busybox head -n 1)
    fi
    rm -f /data/local/tmp/p2p_ui.xml
    if [ -n "$BOUNDS" ]; then
        set -- $BOUNDS
        CX=$(( ($1 + $3) / 2 ))
        CY=$(( ($2 + $4) / 2 ))
        log "Auto-clicking Approve at ${CX},${CY}"
        input tap "$CX" "$CY" >/dev/null 2>&1
        return 0
    fi
    return 1
}

# Background watcher for WPS overlap, group formation failures, and first video frame render
start_auto_accept() {
    logcat -c >/dev/null 2>&1
    (
        trap '' HUP
        logcat -v raw -s wpa_supplicant RTMediaPlayerClient 2>/dev/null | while read line; do
            case "$line" in
                *WPS-OVERLAP-DETECTED*|*P2P-GROUP-FORMATION-FAILURE*)
                    if is_enabled; then
                        log "Detected WPS overlap / formation failure; flushing p2p0"
                        arm_wfd
                    fi
                    ;;
                *"New video size"*|*"info/warning (3, 0)"*)
                    touch /data/local/tmp/jac_wfd_ready 2>/dev/null
                    chmod 666 /data/local/tmp/jac_wfd_ready 2>/dev/null
                    ;;
            esac
        done
    ) &
    ACCEPT_PID=$!
    echo "$ACCEPT_PID" > "$ACCEPT_PIDFILE"
}

echo "=== JAC WFD Daemon started PID=$$ ===" > "$LOG"
# Wait up to 45s on cold boot for Android WifiP2pService to finish initializing p2p0
BOOT_WAIT=0
while [ "$BOOT_WAIT" -lt 45 ]; do
    case "$(dumpsys wifip2p 2>/dev/null | busybox grep 'curState=')" in
        *InactiveState*|*Group*)
            break
            ;;
    esac
    sleep 1
    BOOT_WAIT=$((BOOT_WAIT + 1))
done
arm_wfd
start_auto_accept
ARMED=1
IDLE_TICKS=0
STUCK_TICKS=0
UI_SHOWN=0
LAST_WPA_PID=$(busybox pidof wpa_supplicant 2>/dev/null)

while true; do
    if ! is_enabled; then
        if [ "$ARMED" -eq 1 ]; then
            stop_wfd
            ARMED=0
        fi
        STUCK_TICKS=0
        sleep 1
        continue
    fi

    if [ "$ARMED" -eq 0 ]; then
        arm_wfd
        ARMED=1
        IDLE_TICKS=0
        STUCK_TICKS=0
    fi

    # If wpa_supplicant restarted (e.g. Wi-Fi toggled or cold-boot reset), re-arm p2p0 immediately
    CUR_WPA_PID=$(busybox pidof wpa_supplicant 2>/dev/null)
    if [ -n "$CUR_WPA_PID" ] && [ "$CUR_WPA_PID" != "$LAST_WPA_PID" ]; then
        LAST_WPA_PID="$CUR_WPA_PID"
        log "Detected wpa_supplicant restart (PID=$CUR_WPA_PID); re-arming p2p0"
        sleep 2
        arm_wfd
        IDLE_TICKS=0
        STUCK_TICKS=0
        continue
    fi

    # Single-owner check for WifiP2pService approval dialog (no uiautomator collisions)
    case "$(dumpsys wifip2p 2>/dev/null | busybox grep 'curState=')" in
        *UserAuthorizing*)
            log "Detected WifiP2pService approval dialog; auto-clicking Approve"
            auto_click_accept
            sleep 1
            continue
            ;;
    esac

    ST=$(wpa_cli -p "$SOCK" -i p2p0 status 2>/dev/null)
    case "$ST" in
        *wpa_state=COMPLETED*)
            IP=$(echo "$ST" | grep "^ip_address=" | cut -d= -f2)
            if [ -z "$IP" ]; then
                IP=$(ip -4 addr show p2p0 2>/dev/null | grep "inet " | awk '{print $2}' | cut -d/ -f1)
            fi
            case "$IP" in
                192.168.*)
                    STUCK_TICKS=0
                    PEER=$(echo "$IP" | awk -F. '{print $1"."$2"."$3".1"}')
                    SUBNET=$(echo "$IP" | awk -F. '{print $1"."$2"."$3".0/24"}')
                    log "P2P CONNECTED ip=$IP peer=$PEER"

                    ip route replace "$SUBNET" dev p2p0 2>/dev/null
                    mkdir -p /tmp/RealtekTmp /tmp/wfd
                    chmod 777 /tmp/RealtekTmp /tmp/wfd
                    rm -f /tmp/RealtekTmp/miracast_wifi_source /tmp/RealtekTmp/miracast_hdcp2_info /data/local/tmp/jac_wfd_ready

                    am start -n com.jac.cast/.MiracastActivity >/dev/null 2>&1
                    UI_SHOWN=1
                    service call tv 77 i32 24 i32 0 i32 0 i32 1920 i32 1080 >/dev/null 2>&1
                    service call tv 255 i32 0 i32 0 i32 1920 i32 1080 >/dev/null 2>&1
                    service call tv 207 i32 10 >/dev/null 2>&1
                    service call tv 394 i32 0 >/dev/null 2>&1
                    service call tv 389 i32 0 >/dev/null 2>&1

                    # Pause wlan0 background scanning while casting (reduces single-radio 2.4GHz stutter)
                    wpa_cli -p "$SOCK" -i wlan0 scan_interval 300 >/dev/null 2>&1
                    log "Launching rtk_wfd miracast://${PEER}:7236"
                    LD_PRELOAD=/data/local/tmp/libwfd_unblock.so /system/bin/rtk_wfd "miracast://${PEER}:7236" >> "$LOG" 2>&1 &
                    WFD_PID=$!
                    while kill -0 "$WFD_PID" 2>/dev/null; do
                        if ! is_enabled; then
                            kill "$WFD_PID" 2>/dev/null
                            break
                        fi
                        CUR_ST=$(wpa_cli -p "$SOCK" -i p2p0 status 2>/dev/null)
                        case "$CUR_ST" in
                            *wpa_state=COMPLETED*) ;;
                            *)
                                log "P2P disconnected during cast; stopping rtk_wfd"
                                kill "$WFD_PID" 2>/dev/null
                                break
                                ;;
                        esac
                        sleep 2
                    done

                    wpa_cli -p "$SOCK" -i wlan0 scan_interval 15 >/dev/null 2>&1
                    log "Session ended; flushing p2p0 and cleaning up"
                    killall rtk_wfd 2>/dev/null
                    input keyevent 4 >/dev/null 2>&1
                    UI_SHOWN=0
                    sleep 2
                    if is_enabled; then
                        arm_wfd
                        ARMED=1
                    else
                        stop_wfd
                        ARMED=0
                    fi
                    IDLE_TICKS=0
                    STUCK_TICKS=0
                    ;;
                *)
                    if [ "$UI_SHOWN" -eq 0 ]; then
                        rm -f /tmp/RealtekTmp/miracast_wifi_source /data/local/tmp/jac_wfd_ready
                        am start -n com.jac.cast/.MiracastActivity >/dev/null 2>&1
                        UI_SHOWN=1
                    fi
                    STUCK_TICKS=$((STUCK_TICKS + 1))
                    if [ "$STUCK_TICKS" -ge 15 ]; then
                        log "P2P COMPLETED without IP for 15s; flushing & re-arming p2p0"
                        if [ "$UI_SHOWN" -eq 1 ]; then
                            input keyevent 4 >/dev/null 2>&1
                            UI_SHOWN=0
                        fi
                        arm_wfd
                        STUCK_TICKS=0
                    fi
                    ;;
            esac
            ;;
        *wpa_state=ASSOCIATING*|*wpa_state=ASSOCIATED*|*wpa_state=4WAY_HANDSHAKE*|*wpa_state=GROUP_HANDSHAKE*)
            if [ "$UI_SHOWN" -eq 0 ]; then
                rm -f /tmp/RealtekTmp/miracast_wifi_source /data/local/tmp/jac_wfd_ready
                am start -n com.jac.cast/.MiracastActivity >/dev/null 2>&1
                UI_SHOWN=1
            fi
            STUCK_TICKS=$((STUCK_TICKS + 1))
            if [ "$STUCK_TICKS" -ge 15 ]; then
                log "P2P handshake stuck for 15s; flushing & re-arming p2p0"
                if [ "$UI_SHOWN" -eq 1 ]; then
                    input keyevent 4 >/dev/null 2>&1
                    UI_SHOWN=0
                fi
                arm_wfd
                STUCK_TICKS=0
            fi
            ;;
        *)
            if [ "$UI_SHOWN" -eq 1 ]; then
                input keyevent 4 >/dev/null 2>&1
                UI_SHOWN=0
            fi
            STUCK_TICKS=0
            IDLE_TICKS=$((IDLE_TICKS + 1))
            if [ "$IDLE_TICKS" -ge 15 ]; then
                wpa_cli -p "$SOCK" -i p2p0 set device_name JAC-55-TV >/dev/null 2>&1
                wpa_cli -p "$SOCK" -i p2p0 set wifi_display 1 >/dev/null 2>&1
                wpa_cli -p "$SOCK" -i p2p0 wfd_subelem_set 0 000600111c440032 >/dev/null 2>&1
                wpa_cli -p "$SOCK" -i p2p0 p2p_set listen_channel 6 >/dev/null 2>&1
                wpa_cli -p "$SOCK" -i p2p0 p2p_listen >/dev/null 2>&1
                IDLE_TICKS=0
            fi
            ;;
    esac
    sleep 1
done
