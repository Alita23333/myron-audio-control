#!/system/bin/sh
# Verification only: never repair a failed early mount after policy caching.
MODDIR=${0%/*}
sleep 5
{
    echo "service_verification_only=yes"
    for NAME in init zygote64 audioserver audiohalservice.qti; do
        if [ "$NAME" = init ]; then PIDS=1; else PIDS=$(pidof "$NAME"); fi
        for PID in $PIDS; do
            echo "process=$NAME pid=$PID"
            sha256sum "/proc/$PID/root/odm/etc/audio/audio_lowpower_app_list.xml" "/proc/$PID/root/odm/etc/audio/audio_effects_config.json"
            grep -E 'audio_lowpower_app_list.xml|audio_effects_config.json' "/proc/$PID/mountinfo"
        done
    done
} >> "$MODDIR/boot-status.log" 2>&1
# Profile 0 EQ is journaled because DAX can persist its last value.
(
    R="$MODDIR/runtime"
    if [ ! -f "$R/clarity-owned" ] && ! grep -Eq '"clarity"[[:space:]]*:[[:space:]]*true' "$R/current/config.json"; then
        exit 0
    fi
    while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 2; done
    export CLASSPATH="$MODDIR/lib/app-catalog.jar"
    app_process /system/bin dev.myron.audio.Clarity
    if [ -f "$R/clarity-owned" ]; then
        timeout 10 app_process /system/bin dev.myron.audio.Clarity restore
    fi
) > "$MODDIR/runtime/clarity-service.log" 2>&1 &
# Separate from file-mount verification. No late bind mounts are attempted.
# Stock bass selection exits immediately; enabled selection has guarded ownership.
exec "$MODDIR/bin/bassctl" run >> "$MODDIR/runtime/bass-service.log" 2>&1
