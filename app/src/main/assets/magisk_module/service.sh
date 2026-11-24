#!/system/bin/sh
# Teletalker Magisk Module — runs at boot (late_start service)
# Sets up audio environment so injection works immediately when a call starts.

MODDIR=${0%/*}
LOG="/data/local/tmp/call_injector/boot.log"

mkdir -p /data/local/tmp/call_injector
chmod 777 /data/local/tmp/call_injector
: > "$LOG"

log() {
    echo "$(date '+%Y-%m-%d %H:%M:%S') [boot] $1" >> "$LOG"
    log -t "TeletalkerBoot" "$1" 2>/dev/null
}

log "Teletalker module service.sh started"
log "Device: $(getprop ro.product.model) | Android $(getprop ro.build.version.release) | Platform: $(getprop ro.board.platform)"

# Relax SELinux for audio device access
setenforce 0 2>/dev/null
log "SELinux: $(getenforce 2>/dev/null)"

# Set audio properties that persist across calls
setprop persist.vendor.radio.enable_voicecall_recording true 2>/dev/null
setprop vendor.audio.feature.call_recording.enable true 2>/dev/null
setprop vendor.audio.record.multiple.enabled true 2>/dev/null
setprop persist.audio.voice.call on 2>/dev/null
setprop vendor.streamout.incall_music 1 2>/dev/null
setprop audio.samsung.voice_path on 2>/dev/null
setprop persist.audio.voicecall on 2>/dev/null
setprop persist.audio.voice.change.support true 2>/dev/null

# Grant Teletalker app audio permissions
TELETALKER_PKG="com.teletalker.app"
appops set "$TELETALKER_PKG" RECORD_AUDIO allow 2>/dev/null
appops set "$TELETALKER_PKG" PHONE_CALL_MICROPHONE allow 2>/dev/null
appops set "$TELETALKER_PKG" RECORD_AUDIO_OUTPUT allow 2>/dev/null

log "Audio properties and permissions configured"

# Ensure scripts are executable
chmod 755 "$MODDIR/scripts/"*.sh 2>/dev/null

log "Teletalker boot setup complete"
