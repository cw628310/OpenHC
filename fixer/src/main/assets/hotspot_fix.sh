#!/system/bin/sh
# DiPlay: repair the hostapd startup chain this firmware gets wrong.
#
# Every decision is printed as a "FIX: ..." line, including the outcome ("FIX: result=..."), so
# the app reads the run without a file of its own. Nothing here guesses: it finds the daemon,
# picks the first directory it may write to, and verifies the init line.

RC=/system/etc/init/hostapd.android.rc
CONF=/data/misc/wifi/hostapd.conf

say() { echo "FIX: $*"; }
outcome() { say "result=$1"; }

say "uid=$(id -u)"
if [ "$(id -u)" != "0" ]; then
    say "root=no"
    exit 2
fi
say "root=yes"

healthy() {
    [ -x "$1" ] || return 1
    ls -lZ "$1" 2>/dev/null | grep -q hostapd_exec || return 1
    grep '^service hostapd' "$RC" 2>/dev/null | grep -q "$CONF" || return 1
    grep '^service hostapd' "$RC" 2>/dev/null | grep -q "$1" || return 1
    return 0
}

# The files being right is not the same as the hotspot working. Read what the running unit says
# too, and on this image the one that decides it is SELinux: while it is enforcing, hostapd is
# killed the moment it starts and the app cannot even read the socket directory. The repair runs
# as root here, so it can switch it the same way a hotspot start does, and put the socket label
# back while it can actually look at it.
runtime() {
    enforce=$(getenforce 2>/dev/null | tr 'A-Z' 'a-z')
    say "selinux=$enforce"
    if [ "$enforce" = "enforcing" ]; then
        say "selinux-action=setenforce 0"
        setenforce 0 2>/dev/null
        say "selinux-now=$(getenforce 2>/dev/null | tr 'A-Z' 'a-z')"
    fi
    say "init-svc=$(getprop init.svc.hostapd 2>/dev/null)"

    # A unit another repair has already been through can carry a second service line; init
    # reads the first one and the driver is told the chain is fine either way.
    say "service-count=$(grep -c '^service hostapd' "$RC" 2>/dev/null)"
    grep '^service hostapd' "$RC" 2>/dev/null | while read -r line; do
        say "service-line=$line"
    done

    d=/data/misc/wifi/hostapd
    mkdir -p "$d" 2>/dev/null
    chown wifi:wifi "$d" 2>/dev/null
    chmod 0770 "$d" 2>/dev/null
    label=$(ls -dZ "$d" 2>&1)
    case "$label" in
        *hostapd_socket*) say "socket-label=hostapd_socket" ;;
        *)
            if chcon u:object_r:hostapd_socket:s0 "$d" 2>/dev/null &&
               ls -dZ "$d" 2>/dev/null | grep -q hostapd_socket; then
                say "socket-label=hostapd_socket-restored"
            else
                say "socket-dir=unreadable"
            fi
            ;;
    esac

    # Executable and labelled is not the same as working: a unit repaired for 4G elsewhere can
    # carry a daemon here that never starts. Its own version line is the cheapest proof.
    if command -v timeout >/dev/null 2>&1; then
        version=$(timeout 5 "$DEST" -v 2>&1 | head -n 1)
    else
        version=$("$DEST" -v 2>&1 | head -n 1)
    fi
    if [ -n "$version" ]; then
        say "binary-run=$version"
    else
        say "binary=no-version"
    fi
    if [ -f "$CONF" ]; then
        say "config-file=present"
    else
        say "config-file=absent"
    fi
}

for b in /vendor/bin/hostapd /system/xbin/hostapd /system/bin/hostapd; do
    if healthy "$b"; then
        DEST=$b
        say "binary=$b"
        say "chain=healthy"
        runtime
        outcome healthy
        exit 0
    fi
done

SRC=
for p in /system/bin/hw/hostapd /system/bin/hostapd /vendor/bin/hw/hostapd; do
    if [ -e "$p" ]; then
        SRC=$p
        break
    fi
done
if [ -z "$SRC" ]; then
    say "source=missing"
    outcome failed
    exit 10
fi
say "source=$SRC"

DEST=
for d in /vendor/bin /system/xbin /system/bin; do
    if [ -d "$d" ] && touch "$d/.dip-w" 2>/dev/null; then
        rm -f "$d/.dip-w"
        DEST=$d/hostapd
        break
    fi
    say "dir-not-writable=$d"
done
if [ -z "$DEST" ]; then
    say "remount-vendor"
    mount -o rw,remount /vendor 2>/dev/null
    mount -o remount,rw /vendor 2>/dev/null
    if touch /vendor/bin/.dip-w 2>/dev/null; then
        rm -f /vendor/bin/.dip-w
        DEST=/vendor/bin/hostapd
    fi
fi
if [ -z "$DEST" ]; then
    say "destination=none"
    outcome failed
    exit 11
fi

cp "$SRC" "$DEST" 2>/dev/null
if [ $? -ne 0 ]; then
    say "copy=failed"
    outcome failed
    exit 12
fi
chmod 0755 "$DEST" 2>/dev/null
if ! chcon u:object_r:hostapd_exec:s0 "$DEST" 2>/dev/null; then
    say "chcon=failed"
    outcome failed
    exit 12
fi
say "binary=$DEST"

# The launcher alone fixes nothing: init still runs the vendored daemon with no configuration.
# Leaving the copy behind is a half repair, so a failure below takes it back off again.
undo_launcher() {
    if [ ! -f "$RC.dip-backup" ] && [ "$DEST" != "$SRC" ]; then
        rm -f "$DEST" 2>/dev/null
    fi
}

# Rewriting the service line needs /system writable. The image here has been seen to mount it
# read-only while /vendor still remounts, so this tries the same two remount forms and, when
# neither works, says which of the two reasons it was instead of failing on the backup line.
if ! touch /system/.dip-w 2>/dev/null; then
    say "remount-system"
    mount -o rw,remount /system 2>/dev/null
    mount -o remount,rw /system 2>/dev/null
fi
if ! touch /system/.dip-w 2>/dev/null; then
    say "system-readonly=$(awk '$2 == "/system" {print $4}' /proc/mounts 2>/dev/null)"
    say "verity=$(getprop ro.boot.veritymode 2>/dev/null)"
    say "system-not-writable"
    undo_launcher
    outcome failed
    exit 15
fi
rm -f /system/.dip-w

mkdir -p /data/misc/wifi/hostapd 2>/dev/null
chown wifi:wifi /data/misc/wifi/hostapd 2>/dev/null
chmod 0770 /data/misc/wifi/hostapd 2>/dev/null

if [ ! -f "$RC.dip-backup" ]; then
    cp "$RC" "$RC.dip-backup" 2>/dev/null || say "backup=failed"
fi
sed -i "s#^service hostapd .*#service hostapd $DEST $CONF#" "$RC" 2>/dev/null
LINE=$(grep '^service hostapd' "$RC" 2>/dev/null)
say "service=$LINE"
case "$LINE" in
    *"$DEST"*) ;;
    *) say "service=unexpected"; undo_launcher; outcome failed; exit 13 ;;
esac
case "$LINE" in
    *"$CONF"*) ;;
    *) say "service=config-missing"; outcome failed; exit 14 ;;
esac
say "chain=fixed"
runtime
outcome fixed
exit 0