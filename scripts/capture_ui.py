"""Capture an isolated emulator; sample profiles never initiate a connection."""
import os
from pathlib import Path
import re
import shlex
import subprocess
import time
import xml.etree.ElementTree as ET

adb = os.path.join(os.environ['ANDROID_HOME'], 'platform-tools', 'adb')
out = Path('ui-screenshots')
out.mkdir(exist_ok=True)

def shell(*args):
    return subprocess.check_output([adb, 'shell', *args], text=True)

def capture(name, settle=2):
    print(f'Capturing screen: {name}', flush=True)
    time.sleep(settle)
    (out / f'{name}.png').write_bytes(subprocess.check_output([adb, 'exec-out', 'screencap', '-p']))

def screen_xml():
    shell('uiautomator', 'dump', '/sdcard/rawline-preview.xml')
    xml = shell('cat', '/sdcard/rawline-preview.xml')
    # Google emulator launcher can ANR during boot; never suppress an app ANR.
    if "Pixel Launcher isn't responding" in xml:
        (out / 'launcher-anr.xml').write_text(xml)
        for node in ET.fromstring(xml).iter('node'):
            if node.get('resource-id') == 'android:id/aerr_close':
                x1,y1,x2,y2=map(int,re.findall(r'\d+',node.attrib['bounds']))
                shell('input','tap',str((x1+x2)//2),str((y1+y2)//2))
                time.sleep(3)
                shell('uiautomator','dump','/sdcard/rawline-preview.xml')
                return shell('cat','/sdcard/rawline-preview.xml')
    return xml

def scroll_to_text(label):
    for direction in (1,-1):
        for _ in range(4):
            value=screen_xml()
            if any(n.get('text')==label or n.get('content-desc')==label for n in ET.fromstring(value).iter('node')): return value
            shell('input','swipe','600','1800' if direction==1 else '1200','600','1200' if direction==1 else '1800','250')
            time.sleep(.4)
    return screen_xml()

def tap_text(text, *, first=False):
    xml = scroll_to_text(text)
    (out / 'last-screen.xml').write_text(xml)
    nodes = list(ET.fromstring(xml).iter('node'))
    for node in nodes if first else reversed(nodes):
        if node.get('text') == text or node.get('content-desc') == text:
            x1, y1, x2, y2 = map(int, re.findall(r'\d+', node.attrib['bounds']))
            shell('input', 'tap', str((x1+x2)//2), str((y1+y2)//2))
            time.sleep(2)
            return
    raise RuntimeError(f'UI control missing: {text}')

def confirm_import_group(new=False):
    # A shared subscription URL in the groups list mode asks what it is: a new subscription group here.
    if new and 'Create new subscription group' in screen_xml():
        capture('36-import-url-choice')
        tap_text('Create new subscription group')
        time.sleep(3)
        return
    # Profiles are imported straight into the current group since the direct import; older builds still ask where.
    if 'Add to an existing group' not in screen_xml():
        return
    capture('36-import-destination')
    if not new:
        tap_text('Add to an existing group')
        nodes=[n for n in ET.fromstring(screen_xml()).iter('node') if n.get('class')=='android.widget.CheckedTextView']
        if nodes:
            target=next((n for n in nodes if n.get('text')=='Server list'),nodes[0])
            tap_text(target.get('text'))
            capture('37-import-confirmation')
            tap_text('OK')
            return
        tap_text('Cancel')
    tap_text('Create a group / subscription')
    time.sleep(2)
    if not any(n.get('content-desc') == 'Apply' or n.get('text') == 'Apply' for n in ET.fromstring(screen_xml()).iter('node')):
        tap_text('Name')
        shell('input','text','Server%slist')
        tap_text('OK')
    capture('38-create-group')
    tap_text('Apply')
    time.sleep(2)

packages = [line.removeprefix('package:').strip() for line in shell('pm', 'list', 'packages').splitlines()
            if line.startswith('package:app.rawline.mobile')]
assert len(packages) == 1, 'Expected one isolated Rawline installation'
activity = packages[0] + '/app.rawline.mobile.ui.MainActivity'
api = int(shell('getprop', 'ro.build.version.sdk').strip())
if api >= 33:
    shell('pm', 'grant', packages[0], 'android.permission.POST_NOTIFICATIONS')
shell('dumpsys', 'deviceidle', 'whitelist', '+' + packages[0])
shell('am', 'force-stop', packages[0])
# Oreo's logd can refuse to clear the busy main buffer during boot.
# Keep the crash buffer intact and check only new crash records.
initial_crashes = shell('logcat', '-b', 'crash', '-d')
for attempt in range(3):
    if subprocess.call([adb, 'shell', 'logcat', '-b', 'main', '-c']) == 0:
        break
    time.sleep(1)
time.sleep(3)
shell('am', 'start', '-n', activity)
time.sleep(8)
screen_xml()
capture('01-home-empty')
# The Nougat and Oreo jobs exercise the group picker. Settings coverage runs on the current image.
if api > 27:
    shell('input','swipe','1','650','700','650','400')
    assert 'Configuration' not in screen_xml() and 'Sing-box dashboard' not in screen_xml(), 'Legacy navigation drawer opened'
    # An edge swipe can be Android's Back gesture on the home page; resume the app before checking its controls.
    shell('am','start','-n',activity);time.sleep(3)

    tap_text('Settings')
    capture('03-settings')
    for label,name in [('TUN and proxy settings','27-tun-settings'),('Core settings','28-core-settings')]:
        tap_text(label);capture(name)
        if label=='TUN and proxy settings':
            tap_text('MTU'); tap_text('Enter manually'); capture('30-custom-mtu')
            assert 'OK' in screen_xml() and 'Cancel' in screen_xml(), 'Custom MTU actions missing'
            tap_text('Cancel')
        if label=='Core settings':
            tap_text('Latency test URL');capture('29-ping-url-dialog')
            assert 'OK' in screen_xml() and 'Cancel' in screen_xml(), 'Latency URL actions missing'
            tap_text('Cancel')
        shell('input','keyevent','4');time.sleep(2)
        assert 'General settings' in screen_xml(), 'Settings back navigation returned to home'

    tap_text('Backup and restore');tap_text('Local');capture('32-backup-buttons')
    assert 'Rawline Desktop' in screen_xml(), 'Desktop backup format label missing'
    shell('input','keyevent','4');time.sleep(2)
    shell('input','keyevent','4');time.sleep(2)
    tap_text('Routing settings')
    capture('02-routing')
    assert 'AdBlock' in screen_xml(), 'Routing options missing'
    tap_text('Routing profiles');capture('25-route-profiles')
    shell('input','keyevent','4');time.sleep(2)
    assert 'Routing profiles' in screen_xml(), 'Back from routes did not return to routing settings'

    shell('input', 'keyevent', '4')
    time.sleep(2)
for label in ('Finland-demo', 'Sweden-demo', 'Germany-demo'):
    # Documentation-only TEST-NET address, never a real account or server.
    from urllib.parse import quote
    name=('🇫🇮 '+label) if label=='Finland-demo' else label
    shell('am', 'start', '-n', activity, '-a', 'android.intent.action.VIEW', '-d',
          'socks5://192.0.2.1:1080#'+quote(name))
    time.sleep(2)
    # Existing import flow asks for confirmation; retain a diagnostic screenshot if it differs.
    try:
        tap_text('Yes')
        confirm_import_group()
        for attempt in range(12):
            if label in screen_xml() and 'Confirm you want' not in screen_xml():
                break
            time.sleep(1)
        time.sleep(2)
    except RuntimeError:
        capture('04-import-dialog')
        break
capture('05-profiles')
profile_xml = screen_xml()
(out / 'profiles-screen.xml').write_text(profile_xml)
# This is a fresh CI emulator with documentation-only fixtures, never the user's device.
(out / 'emulator-logcat.txt').write_text(shell('logcat', '-d'))
for name in ('core.log', 'core.log.prev'):
    try:
        (out / name).write_text(shell('run-as', packages[0], 'cat', 'files/' + name))
    except subprocess.CalledProcessError:
        pass
assert 'Finland-demo' in profile_xml, 'Imported demo profile is missing from the home screen'
assert 'Server list' in profile_xml and 'text="Default"' not in profile_xml,'Standalone profiles did not go to Server list'
assert 'content-desc="Flag: FI"' in profile_xml or 'content-desc="Country flag: FI"' in profile_xml,'The profile country flag is missing'
header=next(n.get('bounds') for n in ET.fromstring(screen_xml()).iter('node') if n.get('content-desc')=='Settings')
shell('input','swipe','600','1800','600','1200','300');time.sleep(.5)
assert next(n.get('bounds') for n in ET.fromstring(screen_xml()).iter('node') if n.get('content-desc')=='Settings')==header, 'Dashboard header moved with subscriptions'
shell('input','swipe','600','1200','600','2000','300');time.sleep(.5)


# Controlled local subscription, including metadata. No external account or server is contacted.
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import threading
import base64
class Fixture(BaseHTTPRequestHandler):
    def do_GET(self):
        body=b"socks5://192.0.2.2:1080#Subscription-Finland\nsocks5://192.0.2.3:1080#Subscription-Sweden"
        if self.path.startswith("/scroll"):
            body="\n".join(f"socks5://192.0.2.4:{1080+i}#ScrollTest-{i:02}" for i in range(24)).encode()
        self.send_response(200)
        self.send_header('Content-Type','text/plain')
        self.send_header('Subscription-Userinfo','upload=524288; download=1048576; total=10485760; expire=2000000000')
        if self.path.startswith('/demo'):
            self.send_header('Announce', 'Demo subscription description')
        self.end_headers();self.wfile.write(body)
    def log_message(self,*args): pass
server=ThreadingHTTPServer(('127.0.0.1',8866),Fixture)
threading.Thread(target=server.serve_forever,daemon=True).start()
subprocess.check_call([adb,'reverse','tcp:8866','tcp:8866'])
shell('am','start','-n',activity,'-a','android.intent.action.SEND','-t','text/plain','--es','android.intent.extra.TEXT','http://127.0.0.1:8866/demo#Demo%20subscription')
time.sleep(2)
confirm_import_group(new=True)
for attempt in range(15):
    xml=screen_xml()
    if 'Subscription-Finland' in xml: break
    xml=scroll_to_text('Subscription-Finland')
    if 'Subscription-Finland' in xml: break
    time.sleep(1)
assert 'Subscription-Finland' in xml,'Subscription was not added to the dashboard'
capture('06-subscription-expanded')
subscription_tree = ET.fromstring(screen_xml())
parents = {child: parent for parent in subscription_tree.iter('node') for child in parent}
routing = next(node for node in parents if node.get('content-desc', '').startswith('Routing:'))
header = parents[routing]
title = next(node for node in header.iter('node') if node.get('text') == 'Demo subscription')
routing_start = int(re.findall(r'\d+', routing.attrib['bounds'])[0])
title_start = int(re.findall(r'\d+', title.attrib['bounds'])[0])
assert routing_start == title_start, f'Routing starts at {routing_start}, subscription title at {title_start}'
tap_text('Demo subscription')
assert 'Subscription-Finland' in screen_xml(), 'Tapping the subscription title hid its profiles'
tap_text('Demo subscription', first=True)
tap_text('Server list')
assert 'Finland-demo' in scroll_to_text('Finland-demo'), 'Standalone group did not open'
assert 'Demo subscription description' not in screen_xml(), 'Description from the previous group remained visible'
tap_text('Server list', first=True)
tap_text('Demo subscription')
assert 'Demo subscription description' in scroll_to_text('Subscription-Finland'), 'Profiles appeared before their stored description'

if api <= 27:
    # Reproduce group switching with a non-empty app log in the debug emulator.
    if api in (26, 27) and subprocess.call([adb, 'shell', 'run-as', packages[0], 'id']) == 0:
        subprocess.run([adb, 'shell', 'run-as', packages[0], 'sh', '-c', shlex.quote('cat >> files/core.log')],
                       input='UI test: switching groups\n' * 4096, text=True, check=True, timeout=20)
    for _ in range(3):
        tap_text('Demo subscription', first=True)
        tap_text('Server list')
        assert 'Finland-demo' in scroll_to_text('Finland-demo')
        tap_text('Server list', first=True)
        tap_text('Demo subscription')
        assert 'Subscription-Finland' in scroll_to_text('Subscription-Finland')
    capture('07-nougat-group-switch')
    assert 'FATAL EXCEPTION' not in shell('logcat', '-b', 'crash', '-d').removeprefix(initial_crashes)
    print(f'PASS: API {api} subscription switching')
    raise SystemExit(0)

def profile_bounds(label, tile=False):
    root = ET.fromstring(scroll_to_text(label))
    for node in root.iter('node'):
        if node.get('text')==label:
            if tile:
                parents = {child: parent for parent in root.iter('node') for child in parent}
                while node.get('class') != 'android.widget.FrameLayout':
                    node = parents[node]
            return list(map(int,re.findall(r'\d+',node.attrib['bounds'])))
    raise RuntimeError('Swipe fixture profile missing')

def edit_profile(label):
    _,top,_,bottom=profile_bounds(label)
    center=(top+bottom)//2
    nodes=[n for n in ET.fromstring(screen_xml()).iter('node') if n.get('content-desc')=='Edit']
    assert nodes, 'Profile edit action is missing'
    node=min(nodes,key=lambda n:abs(sum(list(map(int,re.findall(r'\d+',n.attrib['bounds'])))[1::2])//2-center))
    a,b,c,d=map(int,re.findall(r'\d+',node.attrib['bounds']))
    shell('input','tap',str((a+c)//2),str((b+d)//2));time.sleep(2)

def subscription_more(label):
    nodes=list(ET.fromstring(scroll_to_text(label)).iter('node'))
    title=next(n for n in nodes if n.get('text')==label)
    _,top,_,bottom=map(int,re.findall(r'\d+',title.attrib['bounds']))
    center=(top+bottom)//2
    choices=[n for n in nodes if n.get('content-desc')=='More actions']
    more=min(choices,key=lambda n:abs(sum(list(map(int,re.findall(r'\d+',n.attrib['bounds'])))[1::2])//2-center))
    a,b,c,d=map(int,re.findall(r'\d+',more.attrib['bounds']))
    shell('input','tap',str((a+c)//2),str((b+d)//2));time.sleep(2)
# Creating a subscription selects it in the dashboard.
swipe_fixture='Subscription-Finland'
bounds=profile_bounds(swipe_fixture);x1,y1,x2,y2=bounds;y=(y1+y2)//2
tile_left, _, _, _ = profile_bounds(swipe_fixture, tile=True)
# The third swipe action is Share. Tap before the production three-second auto-close;
# UIAutomator can spend most of that time waiting for a stable accessibility tree.
density = int(re.findall(r'\d+', shell('wm', 'density'))[-1])
action_width = 64 * density / 160
share_x = tile_left + round(2.5 * action_width)
shell('input','swipe',str((x1+x2)//2),str(y),str(x2+140),str(y),'350')
capture('08-profile-swipe-actions', settle=.25)
shell('input', 'tap', str(share_x), str(y))
share=screen_xml()
(out / 'share-choices.xml').write_text(share)
assert 'content-desc="URL"' in share and 'content-desc="JSON"' in share and 'QR code' in share,'The three share options are missing'
capture('11-profile-share');tap_text('URL');time.sleep(1)
shell('input','swipe',str((x1+x2)//2),str(y),str(x2+140),str(y),'350')
shell('input','tap',str(x2),str(y))
shell('input','swipe',str(x2-40),str(y),str(x1+20),str(y),'350')
capture('09-profile-swipe-delete')
shell('input','tap',str((x1+x2)//2),str(y))
time.sleep(1)
assert profile_bounds(swipe_fixture)==bounds,'Tap did not restore the profile after a left swipe'
shell('input','swipe',str((x1+x2)//2),str(y),str(x2+140),str(y),'350')
time.sleep(1)
shell('input','tap',str((x1+x2)//2+200),str(y))
time.sleep(1)
assert profile_bounds(swipe_fixture)==bounds,'Tap did not restore the profile after a right swipe'
capture('12-profile-restored')
edit_profile(swipe_fixture)
time.sleep(2)
assert 'SocksSettingsActivity' in shell('dumpsys','activity','activities'),'Edit action did not open the profile editor'
capture('13-profile-editor');shell('input','keyevent','4');time.sleep(2)
tap_text('Demo subscription')
subscription_more('Demo subscription')
menu = screen_xml()
(out / 'subscription-menu.xml').write_text(menu)
assert 'Latency test' in menu and 'Settings' in menu, 'Subscription actions were not shown in the bottom sheet'
capture('14-subscription-menu');tap_text('Pin')
assert 'Demo subscription' in screen_xml(),'Pinned subscription disappeared'
subscription_more('Demo subscription');tap_text('Settings')
assert 'http://127.0.0.1:8866/demo' in screen_xml(),'Editor did not open the selected subscription'
capture('15-subscription-editor');shell('input','keyevent','4');time.sleep(2)
tap_text('Settings');tap_text('Appearance')
for label, name in (
    ('Rawline Grey', 'grey'), ('Rawline White', 'white'),
    ('Rawline Pastel Dark', 'pastel-dark'), ('Rawline Pastel Light', 'pastel-light'),
    ('Rawline OLED', 'oled'),
):
    tap_text('Theme');tap_text(label)
    capture('appearance-' + name)
shell('input','keyevent','4');time.sleep(.3)
shell('input','keyevent','4');time.sleep(2)
capture('21-home-oled')
# Removing a subscription leaves the standalone group available for later imports.
subscription_more('Demo subscription')
tap_text('Delete')
assert 'Demo subscription' not in screen_xml(), 'The deleted subscription is still selected'
assert 'Subscription-Finland' not in screen_xml(), 'Profiles from the deleted subscription are still visible'
capture('24-home-all-deleted')
# Native editors use desktop field slots; these documentation-address fixtures never connect.
from urllib.parse import urlencode, quote
native_links=[
    ('qwdtt-editor','qwdtt://config?'+urlencode({'peer':'192.0.2.1:56000','pass':'test-password','hashes':','.join('test_hash_123456789_'+str(i) for i in range(1,8)),'device_id':'ci-editor','name':'qwdtt-editor'}),4),
    ('csqtt-editor','csqtt://connect?v=2&host=192.0.2.1&peer=46000&password=test-password&name=csqtt-editor&hashes='+'+'.join('test_hash_123456789_'+str(i) for i in range(1,9)),6),
    ('sstp-editor','sstp://fixture:fixture@192.0.2.1?use_server_dns=1#sstp-editor',0),
]
for index,(name,link,slots) in enumerate(native_links):
    shell('am','start','-n',activity,'-a','android.intent.action.VIEW','-d',shlex.quote(link))
    time.sleep(3);tap_text('Yes');confirm_import_group()
    bounds=profile_bounds(name);a,b,c,d=bounds;y=(b+d)//2
    edit_profile(name);time.sleep(2)
    assert 'NativeTransportSettingsActivity' in shell('dumpsys','activity','activities')
    capture('33-native-editor-'+str(slots))
    if slots:
        value = screen_xml()
        assert 'TURN source' in value and 'Bind VK account' not in value and 'test_hash_' not in value
        tap_text('Show account binding')
        value = screen_xml()
        assert 'Bind VK account' in value and 'Bind MAX account' in value, 'The arrow did not open the binding buttons'
        tap_text('TURN source')
        dialog = screen_xml()
        assert 'VK Teams (no account)' in dialog
        capture('34-account-dialog-'+str(slots))
        shell('input','keyevent','4');time.sleep(1)
    if slots==0:
        value=screen_xml()
        assert 'Use VPN server DNS' in value and any(n.get('checked')=='true' for n in ET.fromstring(value).iter('node')), 'Imported SSTP server DNS checkbox is missing or unchecked'
        tap_text('Use VPN server DNS')
    else:
        tap_text('Name')
        node=next(n for n in ET.fromstring(screen_xml()).iter('node') if n.get('class')=='android.widget.EditText')
        a,b,c,d=map(int,re.findall(r'\d+',node.attrib['bounds']))
        shell('input','tap',str((a+c)//2),str((b+d)//2));shell('input','keyevent','123');shell('input','text','x');tap_text('OK')
    draft = screen_xml()
    (out / f'editor-with-draft-{slots}.xml').write_text(draft)
    assert any(n.get('resource-id', '').endswith(':id/action_apply') for n in ET.fromstring(draft).iter('node')), 'Editing did not enable Apply'
    capture('35-editor-with-draft-'+str(slots))
    shell('input','keyevent','4');time.sleep(1)
    if 'NativeTransportSettingsActivity' in shell('dumpsys','activity','top'):
        shell('input','keyevent','4');time.sleep(1)
    edit_profile(name)
    if slots:
        tap_text('Name')
        saved = next(n.get('text') for n in ET.fromstring(screen_xml()).iter('node') if n.get('class')=='android.widget.EditText')
        assert saved == name, 'Back saved a draft without Apply'
        tap_text('Cancel')
    else:
        value = screen_xml()
        assert 'Use VPN server DNS' in value and any(n.get('checked')=='true' for n in ET.fromstring(value).iter('node')), 'Back saved the changed SSTP checkbox'
    shell('input','keyevent','4');time.sleep(1)

# A long controlled list must retain its position on selection and return from settings.
shell('am','start','-n',activity,'-a','android.intent.action.SEND','-t','text/plain','--es','android.intent.extra.TEXT','http://127.0.0.1:8866/scroll#Scroll%20fixture')
time.sleep(4)
confirm_import_group(new=True)
before=scroll_to_text('ScrollTest-16')
def named_bounds(value,name):
    node=next(n for n in ET.fromstring(value).iter('node') if n.get('text')==name)
    return tuple(map(int,re.findall(r'\d+',node.get('bounds'))))
a,b,c,d=named_bounds(before,'ScrollTest-16')
shell('input','tap',str((a+c)//2),str((b+d)//2));time.sleep(1)
assert abs(named_bounds(screen_xml(),'ScrollTest-16')[1]-b)<=3,'Profile selection reset list scroll'
capture('37-home-compact-scrolled')
tap_text('Settings');shell('input','keyevent','4');time.sleep(2)
assert abs(named_bounds(screen_xml(),'ScrollTest-16')[1]-b)<=3,'Return from settings reset list scroll'
print('PASS: profile selection and settings return retain scrolled list position',flush=True)
(out/'ui-actions-result.txt').write_text('PASS: confirmed group selection and named subscription creation; standalone profiles in Server list; URL, QR and JSON sharing; country flags; profile swipe reset in both directions; profile editor; subscription actions; all five Rawline themes.\n')
server.shutdown()
