#!/bin/bash
# Captures des écrans de l'appli (mode démo) sur l'émulateur. Sortie : captures/*.png
set -u
OUT=captures; mkdir -p $OUT; n=0
UI="python3 android-app/tools/ui.py"
shot() { n=$((n+1)); sleep "${2:-3}"; adb exec-out screencap -p > "$OUT/$(printf %02d $n)-$1.png"; echo "capture $n : $1"; }
start() { adb shell am start -W -n "com.socialfeed.app/$1" "${@:2}" >/dev/null; }

adb root >/dev/null; sleep 3
# Appareil en français
adb shell "setprop persist.sys.locale fr-FR; setprop ctl.restart zygote"; sleep 25
adb wait-for-device; until [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ]; do sleep 2; done; sleep 5
adb shell settings put system screen_off_timeout 1800000
adb install -r app-demo.apk >/dev/null
adb shell pm grant com.socialfeed.app android.permission.POST_NOTIFICATIONS 2>/dev/null || true
adb shell am start -W -n com.socialfeed.app/.ui.auth.AuthActivity >/dev/null
shot connexion 6
$UI tap etEmail; $UI type aminata@demo.socialfeed
$UI tap etPassword; $UI type demo1234
adb shell input keyevent 4
$UI tap btnSubmit
$UI wait btnNavFeed 25
home() { adb shell am start -W -f 0x10008000 -n com.socialfeed.app/.ui.feed.MainActivity >/dev/null; $UI wait btnNavFeed 15; sleep 3; }
read W H < <(adb shell wm size | tail -1 | sed 's/.*: //; s/x/ /' | tr -d '\r')
scroll() { adb shell input swipe $((W/2)) $((H*7/10)) $((W/2)) $((H*3/10)) 700; sleep 2; }
shot accueil 8
scroll; shot fil-sondage-evenement 3
scroll; scroll; shot fil-publications 3
home; scroll; $UI tap btnComment; shot commentaires 4
home; $UI tap "Story de Mamadou"; shot story 1.5
home; $UI tap btnCreatePost; shot creer-publication 2
home; start .ui.feed.SearchActivity; $UI type foot; shot recherche 5
home; $UI tap btnNavProfile; shot profil 5
home; $UI tap btnNavGroups; shot discussions 5
$UI tap "Football Guinée"; shot groupe 5
$UI tap "Football Guinée"; shot infos-groupe 4
home; $UI tap btnNavGroups; $UI tap "Découvrir"; shot decouvrir 4
home; $UI tap btnNavNotifications; shot notifications 5
home; $UI tap btnNavLogout; shot reglages 4
adb shell "cmd uimode night yes"; sleep 3
home; shot accueil-mode-sombre 5
adb shell "cmd uimode night no"
adb logcat -d -b crash > $OUT/plantages.txt || true
