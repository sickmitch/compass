#!/usr/bin/env bash
# Read-only diagnostics for the selected device. Use ANDROID_SERIAL for multiple devices.
set -euo pipefail
package=org.compass.cng
case "${1:-release}" in
    release) ;;
    debug) package+=.debug ;;
    *) echo "Usage: $0 [release|debug]" >&2; exit 2 ;;
esac
adb shell dumpsys package "$package" | grep -E 'version(Code|Name)='
adb shell dumpsys notification |
    awk -f "$(dirname "$0")/extract-active-android-notifications.awk" |
    awk -v package="$package" '$1 ~ /^NotificationRecord/ && index($0, "pkg=" package " ") {n++}
        END {print "Active notifications", n+0}'
adb shell dumpsys meminfo "$package" | grep -E 'TOTAL PSS|TOTAL RSS|TOTAL:'
adb shell dumpsys gfxinfo "$package" | grep -E 'Total frames rendered|Janky frames|percentile' || echo 'Frame statistics unavailable'
