"""Isolated emulator VPN lifecycle and HTTP probe smoke test with a local SOCKS fixture."""
import os, re, socket, socketserver, subprocess, threading, time
from pathlib import Path
import xml.etree.ElementTree as ET

adb = os.path.join(os.environ['ANDROID_HOME'], 'platform-tools', 'adb')
out = Path('ui-screenshots'); out.mkdir(exist_ok=True)
hits = []
response_delay = 0.0
stalled_started = []
probe_gate = threading.Event()
probe_gate.set()
def shell(*args):
    return subprocess.check_output([adb, 'shell', *args], text=True)
def has_vpn_network(state):
    # Android 10 includes the underlying link (WIFI|VPN), newer dumps may say only VPN.
    return bool(re.search(r'\bTRANSPORT_VPN\b|\bTransports:\s*(?:[A-Z0-9_]+[| ]+)*VPN\b', state))

def active_tunnels(state):
    # Only current links count. Event histories can retain deleted tun devices.
    current = state.partition("Current Networks:")[2] or state
    current = re.split(r"(?im)^\s*(?:Network Requests|NetworkRequestInfo Logs|NetReassignments|Network Logs):", current, maxsplit=1)[0]
    return set(re.findall(r"\bInterfaceName:\s*(tun\d+)\b", current))

def tun_interfaces():
    return active_tunnels(shell("dumpsys", "connectivity"))

def check_tun_released(active):
    for _ in range(20):
        if not active.intersection(tun_interfaces()):
            return
        time.sleep(.25)
    raise AssertionError("Android still has a TUN interface after disconnect")

def normalize_labels(value):
    tree=ET.fromstring(value)
    for node in tree.iter('node'):
        for key in ('text','content-desc'):
            if key in node.attrib: node.set(key,' '.join(node.get(key).split()))
    return ET.tostring(tree,encoding='unicode')

# API 29's platform dumper requires a full idle second, which a live connected timer cannot guarantee.
ui_dump_command = ['uiautomator', 'dump', '/sdcard/vpn-smoke.xml']
if int(shell('getprop', 'ro.build.version.sdk').strip()) == 29:
    sdk = Path(os.environ['ANDROID_HOME'])
    platform = sorted((sdk/'platforms').glob('android-*/android.jar'))[-1]
    compiler = sorted((sdk/'build-tools').glob('*/d8'))[-1]
    classes = out/'dump-classes'; classes.mkdir(exist_ok=True)
    subprocess.check_call(['javac', '--release', '8', '-cp', str(platform), '-d', str(classes), str(Path(__file__).with_name('SmokeUiDump.java'))])
    archive = out/'ui-dump.zip'
    subprocess.check_call([str(compiler), '--min-api', '29', '--lib', str(platform), '--output', str(archive), str(classes/'SmokeUiDump.class')])
    subprocess.check_call([adb, 'push', str(archive), '/data/local/tmp/rawline-ui-dump.zip'])
    width, height = re.findall(r'(\d+)x(\d+)', shell('wm', 'size'))[-1]
    ui_dump_command = ['CLASSPATH=/data/local/tmp/rawline-ui-dump.zip:/system/framework/uiautomator.jar', 'app_process', '/system/bin', 'SmokeUiDump', '/sdcard/vpn-smoke.xml', width, height]

def xml():
    standard_dump = ['uiautomator', 'dump', '/sdcard/vpn-smoke.xml']
    dump_command = ui_dump_command
    for _ in range(4):
        shell('rm', '-f', '/sdcard/vpn-smoke.xml')
        try:
            dumped = shell(*dump_command)
        except subprocess.CalledProcessError as error:
            if error.returncode != 137:
                raise
            # Under memory pressure, the emulator can kill either accessibility dumper.
            dump_command = standard_dump
            dumped = ''
        if 'dumped to' in dumped:
            break
        # The launcher can show only the splash while the new activity has no accessibility tree.
        time.sleep(1)
    else:
        (out/'idle-failed.png').write_bytes(subprocess.check_output([adb,'exec-out','screencap','-p']))
        (out/'idle-failed-window.txt').write_text(shell('dumpsys','window'))
        raise AssertionError('UIAutomator could not obtain a fresh tree: '+dumped.strip())
    value=shell('cat', '/sdcard/vpn-smoke.xml')
    # Dismiss only the known Google launcher boot ANR, never an application ANR.
    if "Pixel Launcher isn't responding" in value:
        (out/'launcher-anr.xml').write_text(value)
        for node in ET.fromstring(value).iter('node'):
            if node.get('resource-id')=='android:id/aerr_close':
                a,b,c,d=map(int,re.findall(r'\d+',node.attrib['bounds']))
                shell('input','tap',str((a+c)//2),str((b+d)//2));time.sleep(3)
                shell(*ui_dump_command)
                return normalize_labels(shell('cat','/sdcard/vpn-smoke.xml'))
    return normalize_labels(value)
def tap(label, settle=1):
    nodes=list(ET.fromstring(xml()).iter('node'))
    for node in nodes:
        if label in (node.get('text'), node.get('content-desc')):
            a,b,c,d = map(int,re.findall(r'\d+',node.attrib['bounds']))
            shell('input','tap',str((a+c)//2),str((b+d)//2)); time.sleep(settle)
            return
    (out/'vpn-failed.xml').write_text(xml())
    (out/'vpn-failed.png').write_bytes(subprocess.check_output([adb,'exec-out','screencap','-p']))
    raise AssertionError('Missing control: '+label)
def wait_for(value):
    for _ in range(30):
        if value in xml(): return
        time.sleep(1)
    (out/'vpn-failed.xml').write_text(xml())
    raise AssertionError('State not reached: '+value)
def confirm_import_group(name):
    for _ in range(30):
        nodes = list(ET.fromstring(xml()).iter('node'))
        if any(n.get('text') == f'Confirm you want to import profile {name}?' for n in nodes):
            tap('Yes')
        elif any(n.get('text') == name for n in nodes):
            return
        time.sleep(1)
    (out/'vpn-failed.xml').write_text(xml())
    raise AssertionError('Imported profile row not reached: ' + name)

def profile_row(tree, name):
    parents = {child: parent for parent in tree.iter() for child in parent}
    for title in tree.iter('node'):
        if title.get('text') == name:
            labels = parents[title]
            if any(label.get('text') == 'Socks' for label in labels):
                return parents[labels]
    raise AssertionError('SOCKS profile row missing: ' + name)

def profile_latency(name='VPN-smoke'):
    row = profile_row(ET.fromstring(xml()), name)
    return next((n.get('text') for n in row.iter('node') if re.fullmatch(r'[0-9]+ ms',n.get('text',''))),None)

def ping_profile(name):
    row = profile_row(ET.fromstring(xml()), name)
    left, top, right, bottom = map(int, re.findall(r'\d+', row.attrib['bounds']))
    density = int(re.findall(r'\d+', shell('wm', 'density'))[-1])
    y = (top + bottom) // 2
    shell('input', 'swipe', str((left + right) // 2), str(y), str(right - 16), str(y), '350')
    # The tile closes after three seconds. A UIAutomator dump can consume that interval.
    time.sleep(.35)
    shell('input', 'tap', str(left + round(32 * density / 160)), str(y))

def exact(stream,n):
    data=b''
    while len(data)<n:
        chunk=stream.recv(n-len(data))
        if not chunk: raise EOFError()
        data+=chunk
    return data
class Socks(socketserver.BaseRequestHandler):
    def handle(self):
        s=self.request; s.settimeout(90)
        try:
            version,count=exact(s,2); methods=exact(s,count)
            if version!=5 or 0 not in methods: return
            s.sendall(b'\x05\x00')
            version,command,_,kind=exact(s,4)
            if version!=5 or command!=1: return
            size={1:4,4:16}.get(kind)
            if kind==3: size=exact(s,1)[0]
            if size is None: return
            exact(s,size); exact(s,2)
            s.sendall(b'\x05\x00\x00\x01\x7f\x00\x00\x01\x00\x50')
            request=b''
            while b'\r\n\r\n' not in request and len(request)<16384:
                chunk=s.recv(4096)
                if not chunk: return
                request+=chunk
            if b'generate_204' not in request: return
            hits.append(request.split(b'\r\n',1)[0].decode('ascii','replace'))
            if not probe_gate.is_set(): stalled_started.append(time.monotonic())
            probe_gate.wait(90)
            time.sleep(response_delay)
            s.sendall(b'HTTP/1.1 204 No Content\r\nConnection: close\r\nContent-Length: 0\r\n\r\n')
        except (OSError,EOFError): pass
class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address=True
    daemon_threads=True
server=Server(('127.0.0.1',8868),Socks)
threading.Thread(target=server.serve_forever,daemon=True).start()
subprocess.check_call([adb,'reverse','tcp:8868','tcp:8868'])
packages = [line.removeprefix('package:').strip() for line in shell('pm', 'list', 'packages').splitlines()
            if line.startswith('package:app.rawline.mobile') and not line.strip().endswith('.test')]
assert len(packages) == 1, f'Expected one Rawline application package, found {packages}'
package=packages[0]; activity=package+'/app.rawline.mobile.ui.MainActivity'
(out/'tested-build-run.txt').write_text(os.environ.get('TESTED_BUILD_RUN',''))
(out/'tested-package.txt').write_text(shell('dumpsys','package',package))
# Only this disposable CI emulator's application data is reset.
shell('pm','clear',package)
if int(shell('getprop','ro.build.version.sdk').strip()) >= 33:
    shell('pm','grant',package,'android.permission.POST_NOTIFICATIONS')
# Match the full UI fixture preparation when this block runs independently.
shell('dumpsys','deviceidle','whitelist','+'+package)
# The power button continuously pulses while connected. UIAutomator's idle
# detector otherwise waits forever for its bounds to stop changing.
shell('settings','put','global','animator_duration_scale','0')
shell('am','start','-n',activity,'-a','android.intent.action.VIEW','-d','socks5://127.0.0.1:8868#VPN-smoke')
confirm_import_group('VPN-smoke')
# A clean installation also asks about background battery restrictions.
if 'Keep Rawline running' in xml(): tap('Not now')
wait_for('VPN-smoke')
# The isolated SOCKS fixture speaks plain HTTP; production keeps its HTTPS default.
tap('Settings'); tap('Core settings'); tap('Latency test URL')
# The dialog focuses its editor. Retapping coordinates captured before IME resize can dismiss it.
wait_for('android.widget.EditText')
shell('input','keyevent','123'); shell('input','keyevent',*(['67']*256))
shell('input','text','http://example.test/generate_204'); tap('OK')
shell('input','keyevent','4'); shell('input','keyevent','4')
wait_for('VPN-smoke')
shell('am','start','-n',activity,'-a','android.intent.action.VIEW','-d','socks5://127.0.0.1:8868#VPN-queued')
confirm_import_group('VPN-queued')
# Keep the fixture stalled long enough to inspect two independently requested scopes.
tap('Settings');tap('Core settings');tap('Test timeout (ms)')
edit=next(n for n in ET.fromstring(xml()).iter('node') if n.get('class')=='android.widget.EditText')
a,b,c,d=map(int,re.findall(r'\d+',edit.attrib['bounds']))
shell('input','tap',str((a+c)//2),str((b+d)//2));shell('input','keyevent','123')
shell('input','keyevent',*(['67']*12));shell('input','text','60000');tap('OK')
shell('input','keyevent','4');time.sleep(.4);shell('input','keyevent','4');time.sleep(2)
tap('VPN-smoke')
for cycle in range(2):
    tap('Connect or disconnect VPN, Not connected')
    time.sleep(2)
    for _ in range(30):
        screen = xml()
        if 'Connection request' in screen:
            tap('OK')
        elif 'Connect or disconnect VPN, Connected' in screen:
            break
        time.sleep(1)
    wait_for('Connect or disconnect VPN, Connected')
    assert 'Check current connection' in xml(), 'Current connection ping did not reset after reconnect'
    state=shell('dumpsys','connectivity')
    assert has_vpn_network(state), 'No Android VPN network'
    active_tuns = tun_interfaces()
    assert active_tuns, 'VPN started without an Android TUN interface'
    shell('cmd', 'statusbar', 'expand-notifications')
    time.sleep(1)
    shell('cmd', 'statusbar', 'collapse')
    time.sleep(1)
    wait_for('Connect or disconnect VPN, Connected')
    assert active_tuns == tun_interfaces(), 'TUN changed while using the notification shade'
    # A different Android UID must not obtain an unauthenticated local SOCKS path.
    subprocess.check_call([adb,'forward','tcp:18880','tcp:2080'])
    reply=b''
    try:
        with socket.create_connection(('127.0.0.1',18880),timeout=2) as probe:
            probe.settimeout(2); probe.sendall(b'\x05\x01\x00'); reply=probe.recv(2)
    except OSError:
        pass
    assert reply!=b'\x05\x00', 'VPN exposes an unauthenticated local SOCKS listener'
    (out/f'10-vpn-connected-{cycle}.png').write_bytes(subprocess.check_output([adb,'exec-out','screencap','-p']))
    previous=len(hits)
    ping_profile('VPN-smoke')
    for _ in range(30):
        screen=xml()
        assert 'text="Stop"' not in screen and 'text="Latency test"' not in screen, 'Ping opened a testing dialog'
        if len(hits)>previous and profile_latency(): break
        time.sleep(1)
    else:
        (out/'vpn-ping-failed.xml').write_text(screen)
        raise AssertionError(f'Inline ping result was not displayed after {len(hits) - previous} HTTP requests')
    assert len(hits)>previous, 'Latency test did not send HTTP through the SOCKS fixture'
    assert re.search(r'\d+ ms',xml()), 'Successful latency was not saved in the profile row'
    if cycle==0:
        saved_ping=profile_latency()
        previous=len(hits)
        response_delay=.3
        tap('Check current connection', settle=0)
        for _ in range(30):
            screen = xml()
            check_text = next((node.get('text', '') for node in ET.fromstring(screen).iter('node')
                               if node.get('resource-id', '').endswith(':id/current_connection_check')), '')
            reading = re.fullmatch(r'Success: ([0-9]+) ms', check_text)
            if len(hits) > previous and reading:
                (out/'26-current-connection-ping.png').write_bytes(subprocess.check_output([adb,'exec-out','screencap','-p']))
                break
        else:
            (out/'vpn-current-ping-failed.xml').write_text(screen)
            raise AssertionError(f'Current connection result was not shown after {len(hits) - previous} HTTP requests')
        assert profile_latency()==saved_ping, 'Current connection test overwrote profile latency'
        assert int(reading.group(1)) >= 250, 'Current probe did not measure the controlled delay'
        response_delay=0.0
        # 1500 is selected by default; apply a new MTU while the VPN is running.
        tap('Settings');tap('TUN and proxy settings');tap('MTU');tap('9000', settle=.45)
        (out/'36-themed-reload-panel.png').write_bytes(subprocess.check_output([adb,'exec-out','screencap','-p']))
        tap('Apply', settle=0)
        for _ in range(40):
            current = tun_interfaces()
            assert current, 'Lost VPN during settings reload'
            if current.isdisjoint(active_tuns):
                active_tuns = current
                break
            time.sleep(.25)
        else:
            (out/'reload-failed.xml').write_text(xml())
            (out/'reload-connectivity.txt').write_text(shell('dumpsys','connectivity'))
            raise AssertionError('No replacement TUN after settings reload')
        shell('input','keyevent','4');time.sleep(.3);shell('input','keyevent','4');time.sleep(1)
        wait_for('Connect or disconnect VPN, Connected')
        previous = len(hits)
        tap('Check current connection')
        for _ in range(30):
            if len(hits) > previous: break
            time.sleep(.5)
        assert len(hits) > previous, 'No HTTP through replacement VPN'
    tap('Connect or disconnect VPN, Connected')
    wait_for('Connect or disconnect VPN, Not connected')
    check_tun_released(active_tuns)
# Independent speedometers accept a second request while the first probe waits.
probe_gate.clear()
ping_profile('VPN-smoke');ping_profile('VPN-queued')
waiting_xml=xml()
(out/'queued-pings.xml').write_text(waiting_xml)
(out/'31-queued-pings.png').write_bytes(subprocess.check_output([adb,'exec-out','screencap','-p']))
waiting=ET.fromstring(waiting_xml)
assert len([n for n in waiting.iter('node') if n.get('class')=='android.widget.ProgressBar'])>=2, 'Second ping request was ignored instead of showing a spinner'
(out/'31-queued-pings.png').write_bytes(subprocess.check_output([adb,'exec-out','screencap','-p']))
probe_gate.set()
for _ in range(30):
    if profile_latency() and profile_latency('VPN-queued'): break
    time.sleep(1)
else: raise AssertionError('Queued ping did not complete after the first probe')
# A stalled probe must yield to a connection start without a separate cancellation UI.
connect_node=next(n for n in ET.fromstring(xml()).iter('node') if n.get('content-desc')=='Connect or disconnect VPN, Not connected')
a,b,c,d=map(int,re.findall(r'\d+',connect_node.attrib['bounds']))
connect_x,connect_y=(a+c)//2,(b+d)//2
probe_gate.clear()
previous = len(hits)
ping_profile('VPN-smoke')
for _ in range(10):
    if len(hits)>previous: break
    time.sleep(.2)
else: raise AssertionError('Stalled probe did not start')
assert stalled_started and time.monotonic()-stalled_started[-1] < 2.5, 'Probe ended before the connection action'
started = time.monotonic()
shell('input','tap',str(connect_x),str(connect_y))
wait_for('Connect or disconnect VPN, Connected')
assert time.monotonic()-started < 15, 'Connection waited for the stalled probe timeout'
probe_gate.set()
tap('Connect or disconnect VPN, Connected')
wait_for('Connect or disconnect VPN, Not connected')
(out/'vpn-smoke-result.txt').write_text('PASS: Android VPN connected and stopped twice; profile and current-connection HTTP generate_204 probes traversed the local SOCKS fixture; current connection ping stays separate from profile latency; current ping resets after reconnect; independently requested ping scopes show queued spinners and complete; default local SOCKS port rejects unauthenticated access; a connection start preempts a stalled probe.\n')
server.shutdown()
