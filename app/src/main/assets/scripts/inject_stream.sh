#!/system/bin/sh
# Teletalker Audio Injection — fully automatic, no manual config needed.
# Probes tinymix for incall-music controls, tries every match,
# then falls back through tinyplay → direct PCM → drain.

PIPE_DIR="/data/local/tmp/call_injector"
PIPE_PATH="$PIPE_DIR/audio_stream.pipe"
LOG_FILE="$PIPE_DIR/inject.log"
RATE=16000
CHANNELS=1
BITS=16
LT="TeletalkerInject"

log() {
    echo "[inject] $1"
    log -t "$LT" "$1" 2>/dev/null
    echo "$(date '+%H:%M:%S') $1" >> "$LOG_FILE" 2>/dev/null
}

setup() {
    mkdir -p "$PIPE_DIR"
    chmod 777 "$PIPE_DIR"
    : > "$LOG_FILE"

    # Relax SELinux — required for audio device access on most Android 14 devices
    setenforce 0 2>/dev/null

    # Audio properties that help on various manufacturers
    setprop persist.vendor.radio.enable_voicecall_recording true 2>/dev/null
    setprop vendor.audio.feature.call_recording.enable true 2>/dev/null
    setprop vendor.audio.record.multiple.enabled true 2>/dev/null
    setprop persist.audio.voice.call on 2>/dev/null
    setprop vendor.streamout.incall_music 1 2>/dev/null
    setprop audio.samsung.voice_path on 2>/dev/null
    setprop persist.audio.voicecall on 2>/dev/null
    setprop persist.audio.voice.change.support true 2>/dev/null
}

auto_configure_mixer() {
    command -v tinymix >/dev/null 2>&1 || { log "tinymix not found"; return 1; }

    log "Auto-detecting mixer controls..."

    # Dump all controls and find incall/voice music related ones
    MIXER_DUMP=$(tinymix 2>/dev/null)

    # 1) Enable all incall_music / Incall_Music mixer controls
    echo "$MIXER_DUMP" | grep -iE "incall.?music.*mixer.*multimedia|multimedia.*mixer.*incall" | while IFS= read -r line; do
        CTL_NUM=$(echo "$line" | awk '{print $1}')
        CTL_NAME=$(echo "$line" | sed 's/^[0-9]*[[:space:]]*//' | sed 's/[[:space:]]*[0-9]*$//')
        if [ -n "$CTL_NUM" ]; then
            tinymix "$CTL_NUM" 1 2>/dev/null && log "Enabled ctl#$CTL_NUM: $CTL_NAME"
        fi
    done

    # 2) Try known control names by string (covers cases grep misses)
    for NAME in \
        "Incall_Music Audio Mixer MultiMedia1" \
        "Incall_Music_2 Audio Mixer MultiMedia1" \
        "Incall_Music Audio Mixer MultiMedia2" \
        "INCALL_MUSIC_1 Mixer MultiMedia1" \
        "Incall_Music Audio Mixer MultiMedia5" \
        "Incall_Music Audio Mixer MultiMedia9" \
        "Voice Tx Mute" \
        "VoiceMMode1_Tx Mixer SLIM_0_TX_MMode1" \
        "SLIM_0_RX_Voice Mixer VoiceMMode1" \
        "SEC_MI2S_RX_Voice Mixer VoiceMMode1" \
        "TERT_MI2S_RX_Voice Mixer VoiceMMode1" \
        "QUAT_MI2S_RX_Voice Mixer VoiceMMode1" \
        "PRI_MI2S_RX_Voice Mixer VoiceMMode1" \
        "QUIN_MI2S_RX_Voice Mixer VoiceMMode1" \
        "AFE_PCM_RX_Voice Mixer VoiceMMode1" \
        "USB_AUDIO_RX_Voice Mixer VoiceMMode1" \
        "MI2S_RX_Voice Mixer CSVoice" \
        "SLIM_0_RX_Voice Mixer CSVoice" \
    ; do
        if [ "$NAME" = "Voice Tx Mute" ]; then
            tinymix "$NAME" 0 2>/dev/null && log "Set: $NAME = 0"
        else
            tinymix "$NAME" 1 2>/dev/null && log "Set: $NAME = 1"
        fi
    done

    # 3) Samsung-specific
    tinymix 'ABOX UAIF SPK0 Mux' 'SIFS0' 2>/dev/null && log "Samsung ABOX configured"
    tinymix 'MIXER_AIF_IN0 Mux' 'Playback 1' 2>/dev/null && log "Samsung AIF configured"

    # 4) Volume controls
    tinymix 'TX1 Digital Volume' 84 2>/dev/null
    tinymix 'Voice Rx Device Mute' 0 2>/dev/null
    tinymix 'RX0 Digital Volume' 84 2>/dev/null

    log "Mixer configuration complete"
    return 0
}

find_playback_device() {
    # Try multimedia/deep-buffer first from /proc/asound/pcm
    if [ -f /proc/asound/pcm ]; then
        # Multimedia playback
        local LINE=$(grep -iE "multimedia|deep.?buffer" /proc/asound/pcm 2>/dev/null | grep "playback" | head -1)
        if [ -n "$LINE" ]; then
            echo "$LINE" | sed 's/^\([0-9]*\)-\([0-9]*\).*/\1 \2/'
            return 0
        fi
        # Any playback device
        local LINE=$(grep "playback" /proc/asound/pcm 2>/dev/null | head -1)
        if [ -n "$LINE" ]; then
            echo "$LINE" | sed 's/^\([0-9]*\)-\([0-9]*\).*/\1 \2/'
            return 0
        fi
    fi
    # Fallback: card 0 device 0
    echo "0 0"
}

stream_mode() {
    log "=== STREAM MODE START ==="
    log "Android $(getprop ro.build.version.release) | $(getprop ro.product.model) | $(getprop ro.board.platform)"
    setup

    # Create named pipe
    rm -f "$PIPE_PATH"
    mkfifo "$PIPE_PATH" 2>/dev/null || mknod "$PIPE_PATH" p 2>/dev/null
    chmod 666 "$PIPE_PATH"

    if [ ! -p "$PIPE_PATH" ]; then
        log "FATAL: pipe creation failed"
        exit 1
    fi

    echo "PIPE_READY"
    log "Pipe ready"

    auto_configure_mixer

    local DEV_INFO=$(find_playback_device)
    local CARD=$(echo "$DEV_INFO" | awk '{print $1}')
    local DEV=$(echo "$DEV_INFO" | awk '{print $2}')
    log "Playback device: card=$CARD dev=$DEV"

    # Try tinyplay first
    if command -v tinyplay >/dev/null 2>&1; then
        log "Using tinyplay for streaming"
        while [ -p "$PIPE_PATH" ]; do
            tinyplay "$PIPE_PATH" -D "$CARD" -d "$DEV" -c $CHANNELS -r $RATE -b $BITS -p 1024 2>>"$LOG_FILE"
            [ -p "$PIPE_PATH" ] || break
            sleep 0.05
        done
    elif [ -c "/dev/snd/pcmC${CARD}D${DEV}p" ]; then
        log "Using direct PCM write"
        while [ -p "$PIPE_PATH" ]; do
            cat "$PIPE_PATH" > "/dev/snd/pcmC${CARD}D${DEV}p" 2>>"$LOG_FILE"
            [ -p "$PIPE_PATH" ] || break
            sleep 0.05
        done
    else
        log "WARNING: no audio output method, draining pipe to prevent block"
        while [ -p "$PIPE_PATH" ]; do
            cat "$PIPE_PATH" > /dev/null 2>/dev/null
            [ -p "$PIPE_PATH" ] || break
            sleep 0.05
        done
    fi

    log "=== STREAM MODE END ==="
}

file_mode() {
    local AUDIO_FILE="$1"
    [ ! -f "$AUDIO_FILE" ] && { log "File not found: $AUDIO_FILE"; exit 1; }

    setup
    auto_configure_mixer

    local DEV_INFO=$(find_playback_device)
    local CARD=$(echo "$DEV_INFO" | awk '{print $1}')
    local DEV=$(echo "$DEV_INFO" | awk '{print $2}')

    if command -v tinyplay >/dev/null 2>&1; then
        tinyplay "$AUDIO_FILE" -D "$CARD" -d "$DEV" -c $CHANNELS -r $RATE -b $BITS 2>>"$LOG_FILE"
    else
        log "ERROR: tinyplay unavailable"
        exit 1
    fi
}

test_mode() {
    setup
    echo "=== TELETALKER AUDIO DIAGNOSTICS ==="
    echo "Android: $(getprop ro.build.version.release) (SDK $(getprop ro.build.version.sdk))"
    echo "Device: $(getprop ro.product.manufacturer) $(getprop ro.product.model)"
    echo "Hardware: $(getprop ro.hardware) | Platform: $(getprop ro.board.platform)"
    echo "SELinux: $(getenforce 2>/dev/null || echo unknown)"
    echo ""
    echo "=== TOOLS ==="
    echo "tinymix: $(which tinymix 2>/dev/null || echo NOT_FOUND)"
    echo "tinyplay: $(which tinyplay 2>/dev/null || echo NOT_FOUND)"
    echo "tinypcminfo: $(which tinypcminfo 2>/dev/null || echo NOT_FOUND)"
    echo ""
    echo "=== PCM DEVICES ==="
    cat /proc/asound/pcm 2>/dev/null || echo "Cannot read /proc/asound/pcm"
    echo ""
    echo "=== /dev/snd/ ==="
    ls /dev/snd/ 2>/dev/null || echo "Cannot list"
    echo ""
    echo "=== INCALL MUSIC CONTROLS ==="
    if command -v tinymix >/dev/null 2>&1; then
        tinymix 2>/dev/null | grep -iE "incall|music.*mixer|voice.*mixer|multimedia.*voice" || echo "none found"
        echo ""
        echo "=== ALL VOICE CONTROLS ==="
        tinymix 2>/dev/null | grep -iE "voice|call|mute|tx.*mix|rx.*mix" | head -40 || echo "none"
    else
        echo "tinymix not available"
    fi
    echo ""
    echo "=== PLAYBACK DEVICE ==="
    find_playback_device
    echo ""
    echo "=== PCM INFO ==="
    if command -v tinypcminfo >/dev/null 2>&1; then
        local DEV_INFO=$(find_playback_device)
        local CARD=$(echo "$DEV_INFO" | awk '{print $1}')
        local DEV=$(echo "$DEV_INFO" | awk '{print $2}')
        tinypcminfo -D "$CARD" -d "$DEV" 2>/dev/null || echo "Cannot get PCM info"
    fi
    echo ""
    echo "=== DONE ==="
}

cleanup() { rm -f "$PIPE_PATH"; }
trap cleanup EXIT INT TERM

case "$1" in
    stream) stream_mode ;;
    file)   file_mode "$2" ;;
    test)   test_mode ;;
    *)      echo "Usage: $0 {stream|file <path>|test}"; exit 1 ;;
esac
