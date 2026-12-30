#!/usr/bin/env bash
# Drives the debug app on an emulator and checks the timer, notification and chime.
set -u
PKG=nz.jaryd.hitlogger.debug; OUT=ci-out; mkdir -p $OUT; FAIL=0
ok(){ if eval "$2"; then echo "PASS $1"; else echo "FAIL $1"; FAIL=1; fi | tee -a $OUT/results.txt; }
js(){ adb shell "am start -n $PKG/nz.jaryd.hitlogger.MainActivity --es js \"$1\"" >/dev/null; sleep 2; }
shot(){ adb exec-out screencap -p > $OUT/$1.png; }
notes(){ adb shell dumpsys notification --noredact | sed -n '/Notification List/,/^  $/p' | grep -A60 "pkg=$PKG"; }
last(){ adb logcat -d -s HitTest:I | grep 'js=' | tail -1; }
fired(){ adb logcat -d -s HitTimer:I | grep -c "$1"; }
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS
adb shell settings put system screen_off_timeout 600000
adb logcat -c
adb shell am start -W -n $PKG/nz.jaryd.hitlogger.MainActivity; sleep 12; shot 1-open
js "document.title+'|'+routine().ex.length+'|'+!!NATIVE"; last
ok "page opens inside the app" 'last | grep -q "HIT Logger|10|true"'

# on screen: a real tick on Triceps Pushdown (15s RP rest)
js "document.querySelector('[data-done=a_tri]').click();1"; sleep 1
notes > $OUT/notification.txt
ok "countdown notification showing" 'grep -q "rest_running" $OUT/notification.txt'
ok "notification counts down" 'grep -qi "chronometerCountDown=.*true" $OUT/notification.txt'
adb shell cmd statusbar expand-notifications; sleep 2; shot 2-shade; adb shell cmd statusbar collapse; sleep 14
ok "chimes on screen" '[ "$(fired "chime played")" = 1 ] && [ "$(fired "visible=true")" = 1 ]'
js "String(timerEl.hidden)+endAt"; last; ok "page timer cleared" 'last | grep -q "true0"'

# in another app
js "startRest(20,'Rest');1"; adb shell am start -a android.settings.SETTINGS >/dev/null; sleep 5; shot 3-other-app
sleep 13; shot 4-done-other-app; sleep 4
ok "chimes in another app" '[ "$(fired "chime played")" = 2 ] && [ "$(fired "visible=false")" = 1 ]'
ok "rest done alert showing" 'notes | grep -q "rest_done"'

# screen off
js "startRest(20,'Rest');1"; adb shell input keyevent KEYCODE_SLEEP; sleep 24
ok "chimes with screen off" '[ "$(fired "chime played")" = 3 ]'
adb shell input keyevent KEYCODE_WAKEUP; adb shell wm dismiss-keyguard; sleep 2

# buttons on the notification
press(){ adb shell "am start -n $PKG/nz.jaryd.hitlogger.MainActivity --es press \"$1\"" >/dev/null; sleep 2; }
js "startRest(60,'Rest');document.title='E'+endAt;1"; js "'before '+document.title+' '+endAt+' '+NATIVE.endAt()"; last
press "+15s"; js "document.hidden+' '+countEl.textContent+' '+onNativeRest+''"; js "'after '+document.title+' '+endAt+' '+NATIVE.endAt()"; last
ok "+15s button updates page" 'last | python3 -c "import re,sys; a=[int(x) for x in re.findall(r\"\d{13}\",sys.stdin.read())]; print(a); sys.exit(not (len(a)==3 and a[1]-a[0]==15000 and a[1]==a[2]))"'
adb shell cmd statusbar expand-notifications; sleep 2; shot 5-buttons; adb shell cmd statusbar collapse; sleep 1
press "Skip"; js "'end'+endAt+timerEl.hidden"; last; ok "Skip button clears page" 'last | grep -q end0true'
ok "countdown notification gone" '! notes | grep -q rest_running'
ok "skipped rest stays silent" '[ "$(fired "chime played")" = 3 ]'

# data survives, and the app works with no connection
js "progFor('a_squat')[0].w=33;saveProgress();1"; adb shell cmd connectivity airplane-mode enable; adb shell am force-stop $PKG; sleep 1
adb shell am start -W -n $PKG/nz.jaryd.hitlogger.MainActivity; sleep 8; js "'w'+progFor('a_squat')[0].w"; last
ok "opens offline with data kept" 'last | grep -q w33'
adb logcat -d -b crash > $OUT/crash.txt; ok "no crashes" '! grep -q "$PKG" $OUT/crash.txt'
adb logcat -d -s HitTimer HitTest AndroidRuntime chromium > $OUT/log.txt
pip install -q pillow --break-system-packages >/dev/null 2>&1
python3 - <<'P'
import glob,base64,io
from PIL import Image
for f in sorted(glob.glob('ci-out/*.png')):
    im=Image.open(f).convert('RGB'); im.thumbnail((420,940)); b=io.BytesIO(); im.save(b,'JPEG',quality=60)
    d=base64.b64encode(b.getvalue()).decode()
    for k in range(0,len(d),4000): print('IMG',f.split('/')[-1],d[k:k+4000])
P
grep -E 'Hit(Timer|Test)' $OUT/log.txt | sed 's/^/TRACE /'
cat $OUT/results.txt; ! grep -q FAIL $OUT/results.txt
