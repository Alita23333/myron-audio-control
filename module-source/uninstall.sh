#!/system/bin/sh
# Restore only our owned bass coefficient. Full reboot removes hooks/mounts.
MODDIR=${0%/*}
if [ -d "$MODDIR/runtime" ]; then
    touch "$MODDIR/runtime/clarity-stop"
    if [ -f "$MODDIR/runtime/clarity-owned" ]; then
        CLASSPATH="$MODDIR/lib/app-catalog.jar" timeout 10 app_process /system/bin dev.myron.audio.Clarity restore
    fi
fi
"$MODDIR/bin/bassctl" restore || true
exit 0
