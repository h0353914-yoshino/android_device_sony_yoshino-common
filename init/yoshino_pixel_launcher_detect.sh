#!/system/bin/sh
# GApps（如 NikGapps Full）可能把 Launcher3 換成 Pixel Launcher；
# 此時設屬性，讓 SystemUI 覆蓋層改指向 Pixel Launcher。
if [ -f /system_ext/priv-app/NexusLauncherRelease/NexusLauncherRelease.apk ] &&
        [ ! -d /system_ext/priv-app/Launcher3QuickStep ]; then
    setprop ro.yoshino.pixel_launcher true
fi
