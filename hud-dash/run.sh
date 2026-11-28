#!/data/data/com.termux/files/usr/bin/sh
# Everyday launcher: keeps hud_dash.py running and restarts it if it ever
# exits unexpectedly (e.g. port busy because Mirroring was still open).
# Stop with Ctrl+C. Extra arguments are passed to hud_dash.py.
cd "$(dirname "$0")" || exit 1
trap 'stopped=1' INT TERM
stopped=0
while [ "$stopped" = 0 ]; do
    python hud_dash.py "$@"
    rc=$?
    # 0 = stopped on purpose (Ctrl+C / kill); 130/143 = killed by a signal.
    case $rc in 0|130|143) break ;; esac
    [ "$stopped" = 0 ] || break
    echo "hud_dash.py exited with $rc; restarting in 5 s (Ctrl+C to quit)" >&2
    sleep 5
done
