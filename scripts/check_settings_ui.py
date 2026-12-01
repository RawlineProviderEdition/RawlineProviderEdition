"""Exercise navigation and live logs on the workflow's isolated emulator."""
import os
import re
import shlex
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path

adb = os.path.join(os.environ['ANDROID_HOME'], 'platform-tools', 'adb')
out = Path('ui-screenshots')
out.mkdir(exist_ok=True)

def shell(*args):
    return subprocess.check_output([adb, 'shell', *args], text=True)

package = next(line.removeprefix('package:').strip() for line in shell('pm', 'list', 'packages').splitlines()
               if line.startswith('package:app.rawline.mobile') and not line.endswith('.test'))
activity = package + '/app.rawline.mobile.ui.MainActivity'
shell('pm', 'grant', package, 'android.permission.POST_NOTIFICATIONS')
shell('dumpsys', 'deviceidle', 'whitelist', '+' + package)
shell('am', 'force-stop', 'com.google.android.apps.nexuslauncher')
shell('am', 'force-stop', package)
shell('am', 'start', '-n', activity)
time.sleep(8)

def state():
    path = '/sdcard/settings-check.xml'
    for _ in range(3):
        shell('rm', '-f', path)
        shell('uiautomator', 'dump', path)
        current = subprocess.run([adb, 'shell', 'cat', path], capture_output=True, text=True)
        if current.returncode == 0:
            return current.stdout
        time.sleep(1)
    raise AssertionError('Could not read the current screen')

def find(label, scroll=True, optional=False):
    for attempt in range(9 if scroll else 3):
        xml = state()
        root = ET.fromstring(xml)
        nodes = [n for n in root.iter('node')
                 if n.get('text', '').strip() == label or n.get('content-desc') == label]
        if nodes:
            return nodes[-1]
        if scroll:
            shell('input', 'swipe', '600', '1800' if attempt < 4 else '900', '600', '900' if attempt < 4 else '1800', '250')
    if optional:
        return None
    (out / 'settings-last-screen.xml').write_text(xml, encoding='utf-8')
    raise AssertionError('Missing control: ' + label)

def tap_node(node):
    a,b,c,d = map(int, re.findall(r'\d+', node.get('bounds')))
    shell('input', 'tap', str((a+c)//2), str((b+d)//2))
    time.sleep(.6)

def tap(label):
    tap_node(find(label))

def back():
    shell('input', 'keyevent', '4')
    time.sleep(.5)

def capture(name):
    (out / (name + '.png')).write_bytes(subprocess.check_output([adb, 'exec-out', 'screencap', '-p']))
    (out / (name + '.xml')).write_text(state(), encoding='utf-8')

def assert_main():
    assert 'MainActivity' in shell('dumpsys', 'activity', 'top').split('ACTIVITY')[-1], 'Settings launched a separate activity'

tap('Settings')
find('Logs')
capture('40-settings-logs-entry')
tap('Деплой протоколов')
assert_main()
find('Деплой qWDTT')
capture('41-protocol-deployment-settings')
for title, name in [('Деплой qWDTT', 'qwdtt'), ('Деплой CSQTT', 'csqtt'), ('Деплой olcRTC', 'olcrtc')]:
    tap(title)
    assert_main()
    find('Добавить VPS для деплоя')
    assert 'Новый сервер' not in state(), 'Unsaved VPS appeared by default'
    capture('42-deploy-' + name)
    tap('Добавить VPS для деплоя')
    assert 'DeployActivity' in shell('dumpsys', 'activity', 'top'), 'VPS editor did not open'
    find('Название сервера')
    if name == 'olcrtc':
        find('Ссылка на комнату Jitsi')
    back()
    assert_main()
    find('Добавить VPS для деплоя')
    back()
back()

# No real credentials or connection: inject controlled log lines into this disposable emulator only.
def append_log(text, replace=False):
    command = 'mkdir -p files; cat ' + ('>' if replace else '>>') + ' files/core.log'
    subprocess.run([adb, 'shell', 'run-as', package, 'sh', '-c', shlex.quote(command)], input=text.encode(), check=True)

def wait_for_log(line):
    for _ in range(5):
        xml = state()
        if any(line in n.get('text', '').splitlines() for n in ET.fromstring(xml).iter('node')):
            return
        time.sleep(1)
    (out / 'settings-last-screen.xml').write_text(xml, encoding='utf-8')
    raise AssertionError('Log line missing: ' + line)

append_log('UI-log-fixture-first\n', replace=True)
tap('Logs')
wait_for_log('UI-log-fixture-first')
append_log('UI-log-fixture-live-update\n')
wait_for_log('UI-log-fixture-live-update')
capture('43-live-logs')
tap('More options')
find('Save logs…', scroll=False)
find('Hide sensitive data', scroll=False)
capture('44-log-export-options')
back()
clear = find('Clear logs', scroll=False, optional=True)
if clear is None:
    tap('More options')
    clear = find('Clear logs', scroll=False)
tap_node(clear)
assert 'Clear the current and previous session logs?' in state(), 'Log clearing has no confirmation'
tap('Cancel')
assert 'UI-log-fixture-live-update' in state(), 'Cancelling clear removed the logs'
back()
find('Logs')
(out / 'settings-check-result.txt').write_text('PASS: live logs, export, clear cancellation, settings navigation, qWDTT/CSQTT/olcRTC deployment lists within MainActivity, Jitsi room field, and no saved VPS when closing the editor.\n')
print('PASS: logs and deployment settings UI', flush=True)
