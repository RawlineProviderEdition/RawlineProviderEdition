"""Install the pinned native binaries; Actions retention does not affect builds."""
import hashlib
import io
import json
import subprocess
import tarfile
import tempfile
import urllib.request
from pathlib import Path
from csqtt_compat_archive import input_hashes, inspect_archive

root = Path(__file__).resolve().parent.parent
lock = json.loads((root / 'native-transports.lock.json').read_text())
properties = dict(line.split('=', 1) for line in (root / 'nb4a.properties').read_text().splitlines() if '=' in line)


def same_transport_sources(ref, built):
    """The transports take only qwdtt/ and script/ from Rawline, so a core pin with identical trees reuses them."""
    if ref == built:
        return True
    with tempfile.TemporaryDirectory() as repo:
        git = lambda *args: subprocess.run(['git', '-C', repo, *args], check=True, capture_output=True)
        git('init', '-q')
        git('remote', 'add', 'origin', 'https://github.com/ttrroyy/qThrone')
        git('fetch', '-q', '--depth', '1', 'origin', ref, built)
        return subprocess.run(['git', '-C', repo, 'diff', '--quiet', built, ref, '--', 'qwdtt', 'script']).returncode == 0


core_ref = properties['THRONE_CORE_REF'].strip()
assert same_transport_sources(core_ref, lock['core_commit']), 'Update the transport lock for the new core pin'
for name, expected in lock['inputs'].items():
    assert hashlib.sha256((root / name).read_bytes()).hexdigest() == expected, 'Rebuild transports after changing ' + name
# OpenFlux comes from the engines archive. olcRTC is built separately in the Android build action.
for item in lock['archives']:
    with urllib.request.urlopen(item['url'], timeout=60) as response:
        archive = response.read()
    assert hashlib.sha256(archive).hexdigest() == item['sha256'], 'Native archive checksum mismatch'
    with tarfile.open(fileobj=io.BytesIO(archive), mode='r:gz') as tar:
        files = {}
        for member in tar.getmembers():
            assert member.isfile() and '/' not in member.name and '\\' not in member.name
            files[member.name] = tar.extractfile(member).read()
    assert files['SOURCES.txt'].decode() == item['sources'], 'Transport source pins mismatch'
    for line in files['SHA256SUMS'].decode().splitlines():
        digest, name = line.split()
        assert hashlib.sha256(files[name]).hexdigest() == digest
    assert set(name for name in files if name.endswith('.so')) == {
        'libqwdtt.so', 'libolcrtc.so', 'libopenflux.so', 'libcsqtt_transport.so',
        'libdnstun.so', 'libmasterdns.so', 'libs3bypass.so', 'libslipstream.so', 'libwdttplus.so'}
    for name, data in files.items():
        if name in {'libolcrtc.so', 'OLCRTC-LICENSE'}:
            continue
        if name == 'SOURCES.txt':
            data = b''.join(line for line in data.splitlines(keepends=True) if not line.startswith(b'olcRTC '))
        if name.endswith('.so'):
            output = root / 'deployment/carriers' / item['abi'] / name
        elif name.endswith('-LICENSE') or name == 'SOURCES.txt':
            output = root / 'app/src/main/assets/carrier-licenses' / item['abi'] / name
        else:
            continue
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_bytes(data)
    print('Verified native transports:', item['abi'])

# Small security rebuilds replace only the affected clients, retaining all other pinned transports.
secure = lock.get('secure_socks')
if secure:
    assert same_transport_sources(core_ref, secure['core_commit']), 'Secure SOCKS core pin mismatch'
    for name, expected in secure['inputs'].items():
        assert hashlib.sha256((root / name).read_bytes()).hexdigest() == expected, 'Rebuild secure SOCKS clients after changing ' + name
    assert {item['abi'] for item in secure['archives']} == {item['abi'] for item in lock['archives']}
    for item in secure['archives']:
        with urllib.request.urlopen(item['url'], timeout=60) as response:
            archive = response.read()
        assert hashlib.sha256(archive).hexdigest() == item['sha256'], 'Secure SOCKS archive checksum mismatch'
        files = {}
        with tarfile.open(fileobj=io.BytesIO(archive), mode='r:gz') as tar:
            for member in tar.getmembers():
                assert member.isfile() and '/' not in member.name and '\\' not in member.name
                assert member.name not in files, 'Duplicate archive entry'
                files[member.name] = tar.extractfile(member).read()
        assert set(files) == {'libwdttplus.so', 'libcsqtt_transport.so', 'qWDTT-LICENSE', 'WDTT-Plus-LICENSE', 'CSQTT-LICENSE', 'SOURCES.txt', 'SHA256SUMS', 'SECURITY.json'}
        provenance = json.loads(files['SECURITY.json'])
        for key in ('build_commit', 'core_commit', 'wdtt_commit', 'csqtt_commit', 'inputs'):
            assert provenance[key] == secure[key], 'Secure SOCKS provenance mismatch'
        assert files['SOURCES.txt'].decode() == item['sources']
        sums = dict(line.split()[::-1] for line in files['SHA256SUMS'].decode().splitlines())
        assert set(sums) == {'libwdttplus.so', 'libcsqtt_transport.so'}
        for name, expected in sums.items():
            assert hashlib.sha256(files[name]).hexdigest() == expected, 'Secure SOCKS binary checksum mismatch'
            output = root / 'deployment/carriers' / item['abi'] / name
            output.write_bytes(files[name])
        license_dir = root / 'app/src/main/assets/carrier-licenses' / item['abi']
        for name in ('qWDTT-LICENSE', 'WDTT-Plus-LICENSE', 'CSQTT-LICENSE'):
            (license_dir / name).write_bytes(files[name])
        (license_dir / 'SOCKS-SOURCES.txt').write_bytes(files['SOURCES.txt'])
        print('Verified secure SOCKS transports:', item['abi'])

compat = lock.get('csqtt_compat')
if compat:
    assert compat['core_commit'] == properties['THRONE_CORE_REF'], 'CSQTT compatibility core pin mismatch'
    assert compat['inputs'] == input_hashes(root), 'Rebuild CSQTT compatibility after changing its inputs'
    assert {item['abi'] for item in compat['archives']} == {item['abi'] for item in lock['archives']}
    for item in compat['archives']:
        with urllib.request.urlopen(item['url'], timeout=60) as response:
            archive = response.read()
        assert hashlib.sha256(archive).hexdigest() == item['sha256'], 'CSQTT compatibility archive checksum mismatch'
        expected = {key: compat[key] for key in ('build_commit', 'core_commit', 'csqtt_commit', 'inputs')}
        files = inspect_archive(archive, dict(expected, abi=item['abi']))
        assert files['SOURCES.txt'].decode() == item['sources']
        for name in ('libcsqtt_compat.so',):
            (root / 'deployment/carriers' / item['abi'] / name).write_bytes(files[name])
        license_dir = root / 'app/src/main/assets/carrier-licenses' / item['abi']
        (license_dir / 'CSQTT-Compat-LICENSE').write_bytes(files['CSQTT-Compat-LICENSE'])
        (license_dir / 'CSQTT-Compat-SOURCES.txt').write_bytes(files['SOURCES.txt'])
        print('Verified CSQTT compatibility transport:', item['abi'])

assert 'sstp' in lock, 'Build and pin SSTP before packaging this version'
sstp = lock['sstp']
source_paths = {p.relative_to(root).as_posix() for p in (root / 'carriers/sstp').rglob('*')
                if p.is_file() and (p.suffix in {'.go', '.mod', '.sum'} or p.name == 'LICENSE')}
source_paths.add('scripts/build_sstp.sh')
assert source_paths == set(sstp['inputs']), 'Rebuild SSTP after adding or removing source files'
for name, expected in sstp['inputs'].items():
    assert hashlib.sha256((root / name).read_bytes()).hexdigest() == expected, 'Rebuild SSTP after changing ' + name
assert {item['abi'] for item in sstp['archives']} == {item['abi'] for item in lock['archives']}
for item in sstp['archives']:
    with urllib.request.urlopen(item['url'], timeout=60) as response:
        archive = response.read()
    assert hashlib.sha256(archive).hexdigest() == item['sha256'], 'SSTP archive checksum mismatch'
    files = {}
    with tarfile.open(fileobj=io.BytesIO(archive), mode='r:gz') as tar:
        for member in tar.getmembers():
            assert member.isfile() and '/' not in member.name and '\\' not in member.name
            assert member.name not in files, 'Duplicate SSTP archive entry'
            files[member.name] = tar.extractfile(member).read()
    assert set(files) == {'libsstp.so', 'SSTP-LICENSE', 'SSTP.json', 'SOURCES.txt', 'SHA256SUMS'}
    provenance = json.loads(files['SSTP.json'])
    assert provenance == {'build_commit': sstp['build_commit'], 'abi': item['abi'], 'inputs': sstp['inputs']}, 'SSTP build provenance mismatch'
    assert files['SOURCES.txt'].decode() == item['sources']
    digest, binary = files['SHA256SUMS'].decode().split()
    assert binary == 'libsstp.so' and hashlib.sha256(files[binary]).hexdigest() == digest, 'SSTP binary checksum mismatch'
    (root / 'deployment/carriers' / item['abi'] / binary).write_bytes(files[binary])
    license_dir = root / 'app/src/main/assets/carrier-licenses' / item['abi']
    (license_dir / 'SSTP-LICENSE').write_bytes(files['SSTP-LICENSE'])
    (license_dir / 'SSTP-SOURCES.txt').write_bytes(files['SOURCES.txt'])
    print('Verified SSTP transport:', item['abi'])


assert 'mrtt' in lock, 'Build and pin MRTT before packaging this version'
mrtt = lock['mrtt']
# MRTT 2.4: its own go_client and MDTT client, prepared by Rawline's script/prepare_mrtt.py at the pin in the script.
assert {'scripts/build_mrtt.sh'} == set(mrtt['inputs']), 'Rebuild MRTT after adding or removing source files'
for name, expected in mrtt['inputs'].items():
    assert hashlib.sha256((root / name).read_bytes()).hexdigest() == expected, 'Rebuild MRTT after changing ' + name
assert {item['abi'] for item in mrtt['archives']} == {item['abi'] for item in lock['archives']}
for item in mrtt['archives']:
    with urllib.request.urlopen(item['url'], timeout=60) as response:
        archive = response.read()
    assert hashlib.sha256(archive).hexdigest() == item['sha256'], 'MRTT archive checksum mismatch'
    files = {}
    with tarfile.open(fileobj=io.BytesIO(archive), mode='r:gz') as tar:
        for member in tar.getmembers():
            assert member.isfile() and '/' not in member.name and chr(92) not in member.name
            assert member.name not in files, 'Duplicate MRTT archive entry'
            files[member.name] = tar.extractfile(member).read()
    assert set(files) == {'libmrtt.so', 'libmdtt.so', 'MRTT-LICENSE', 'MRTT.json', 'SOURCES.txt', 'SHA256SUMS'}
    provenance = json.loads(files['MRTT.json'])
    assert provenance == {'build_commit': mrtt['build_commit'], 'abi': item['abi'], 'mrtt_commit': mrtt['mrtt_commit'], 'core_commit': mrtt['core_commit'], 'inputs': mrtt['inputs']}, 'MRTT build provenance mismatch'
    assert files['SOURCES.txt'].decode() == item['sources']
    for line in files['SHA256SUMS'].decode().splitlines():
        digest, binary = line.split()
        assert hashlib.sha256(files[binary]).hexdigest() == digest, 'MRTT binary checksum mismatch'
        (root / 'deployment/carriers' / item['abi'] / binary).write_bytes(files[binary])
    license_dir = root / 'app/src/main/assets/carrier-licenses' / item['abi']
    (license_dir / 'MRTT-LICENSE').write_bytes(files['MRTT-LICENSE'])
    (license_dir / 'MRTT-SOURCES.txt').write_bytes(files['SOURCES.txt'])
    print('Verified MRTT transport:', item['abi'])

csqttr = lock['csqttr']
assert set(csqttr['inputs']) == {'scripts/build_csqttr.sh', 'scripts/prepare_private_csqtt.py'}
for name, expected in csqttr['inputs'].items():
    assert hashlib.sha256((root / name).read_bytes().replace(b'\r\n', b'\n')).hexdigest() == expected, name
assert sorted(item['abi'] for item in csqttr['archives']) == sorted(item['abi'] for item in lock['archives'])
for item in csqttr['archives']:
    with urllib.request.urlopen(item['url'], timeout=60) as response:
        archive = response.read()
    assert hashlib.sha256(archive).hexdigest() == item['sha256'], 'CSQTTR archive checksum mismatch'
    files = {}
    with tarfile.open(fileobj=io.BytesIO(archive), mode='r:gz') as tar:
        for member in tar.getmembers():
            assert member.isfile() and member.name not in files
            files[member.name] = tar.extractfile(member).read()
    assert set(files) == {'libcsqttr.so', 'CSQTTR-LICENSE', 'SOURCES.txt', 'SHA256SUMS'}
    assert files['SOURCES.txt'].decode() == item['sources']
    binary = files['libcsqttr.so']
    assert files['SHA256SUMS'].decode().split() == [hashlib.sha256(binary).hexdigest(), 'libcsqttr.so']
    (root / 'deployment/carriers' / item['abi'] / 'libcsqttr.so').write_bytes(binary)
    license_dir = root / 'app/src/main/assets/carrier-licenses' / item['abi']
    (license_dir / 'CSQTTR-LICENSE').write_bytes(files['CSQTTR-LICENSE'])
    (license_dir / 'CSQTTR-SOURCES.txt').write_bytes(files['SOURCES.txt'])
    print('Verified CSQTTR transport:', item['abi'])

# AIVPN and S3 Bypass: this archive adds libaivpn.so and replaces the transports archive's libs3bypass.so.
assert 'aivpn' in lock, 'Build and pin AIVPN before packaging this version'
aivpn = lock['aivpn']
if True:
    source_paths = {p.relative_to(root).as_posix() for p in [*(root / 'carriers/aivpn').glob('*'), *(root / 'carriers/s3bypass').glob('*.go')]}
    source_paths.add('scripts/build_aivpn.sh')
    assert source_paths == set(aivpn['inputs']), 'Rebuild AIVPN after adding or removing source files'
    for name, expected in aivpn['inputs'].items():
        assert hashlib.sha256((root / name).read_bytes()).hexdigest() == expected, 'Rebuild AIVPN after changing ' + name
    assert {item['abi'] for item in aivpn['archives']} == {item['abi'] for item in lock['archives']}
    for item in aivpn['archives']:
        with urllib.request.urlopen(item['url'], timeout=60) as response:
            archive = response.read()
        assert hashlib.sha256(archive).hexdigest() == item['sha256'], 'AIVPN archive checksum mismatch'
        files = {}
        with tarfile.open(fileobj=io.BytesIO(archive), mode='r:gz') as tar:
            for member in tar.getmembers():
                assert member.isfile() and '/' not in member.name and chr(92) not in member.name
                assert member.name not in files, 'Duplicate AIVPN archive entry'
                files[member.name] = tar.extractfile(member).read()
        assert set(files) == {'libaivpn.so', 'libs3bypass.so', 'AIVPN-LICENSE', 'Xray-fedarisha-LICENSE', 'AIVPN.json', 'SOURCES.txt', 'SHA256SUMS'}
        provenance = json.loads(files['AIVPN.json'])
        assert provenance == {'build_commit': aivpn['build_commit'], 'abi': item['abi'], 'inputs': aivpn['inputs']}, 'AIVPN build provenance mismatch'
        assert files['SOURCES.txt'].decode() == item['sources']
        sums = dict(line.split()[::-1] for line in files['SHA256SUMS'].decode().splitlines())
        assert set(sums) == {'libaivpn.so', 'libs3bypass.so'}
        for name, expected in sums.items():
            assert hashlib.sha256(files[name]).hexdigest() == expected, 'AIVPN binary checksum mismatch'
            (root / 'deployment/carriers' / item['abi'] / name).write_bytes(files[name])
        license_dir = root / 'app/src/main/assets/carrier-licenses' / item['abi']
        for name in ('AIVPN-LICENSE', 'Xray-fedarisha-LICENSE'):
            (license_dir / name).write_bytes(files[name])
        (license_dir / 'AIVPN-SOURCES.txt').write_bytes(files['SOURCES.txt'])
        print('Verified AIVPN and S3 Bypass transports:', item['abi'])

# CottenDNS, Soar, OpenFlux and OpenFlux Key are pinned apart from the other transports.
assert 'dns_engines' in lock, 'Build and pin the DNS engines before packaging this version'
dns = lock['dns_engines']
engine_folders = ('carriers/cottendns', 'carriers/soar', 'carriers/openflux', 'carriers/openfluxkey')
source_paths = {p.relative_to(root).as_posix() for folder in engine_folders for p in (root / folder).rglob('*.go')}
source_paths.add('scripts/build_dns_engines.sh')
assert source_paths == set(dns['inputs']), 'Rebuild the DNS engines after adding or removing source files'
for name, expected in dns['inputs'].items():
    assert hashlib.sha256((root / name).read_bytes()).hexdigest() == expected, 'Rebuild the DNS engines after changing ' + name
assert {item['abi'] for item in dns['archives']} == {item['abi'] for item in lock['archives']}
for item in dns['archives']:
    with urllib.request.urlopen(item['url'], timeout=60) as response:
        archive = response.read()
    assert hashlib.sha256(archive).hexdigest() == item['sha256'], 'DNS engine archive checksum mismatch'
    files = {}
    with tarfile.open(fileobj=io.BytesIO(archive), mode='r:gz') as tar:
        for member in tar.getmembers():
            assert member.isfile() and '/' not in member.name and '\\' not in member.name
            assert member.name not in files, 'Duplicate DNS engine archive entry'
            files[member.name] = tar.extractfile(member).read()
    assert set(files) == {'libcottendns.so', 'libsoar.so', 'libopenflux.so', 'libopenfluxkey.so', 'CottenDNS-LICENSE', 'Soar-LICENSE',
                          'OpenFlux-LICENSE', 'OpenFluxKey-LICENSE', 'DNS.json', 'SOURCES.txt', 'SHA256SUMS'}
    provenance = json.loads(files['DNS.json'])
    assert provenance == {'build_commit': dns['build_commit'], 'abi': item['abi'], 'inputs': dns['inputs']}, 'DNS engine build provenance mismatch'
    assert files['SOURCES.txt'].decode() == item['sources']
    sums = dict(line.split()[::-1] for line in files['SHA256SUMS'].decode().splitlines())
    assert set(sums) == {'libcottendns.so', 'libsoar.so', 'libopenflux.so', 'libopenfluxkey.so'}
    license_dir = root / 'app/src/main/assets/carrier-licenses' / item['abi']
    for name, expected in sums.items():
        assert hashlib.sha256(files[name]).hexdigest() == expected, 'DNS engine binary checksum mismatch'
        (root / 'deployment/carriers' / item['abi'] / name).write_bytes(files[name])
    for name in ('CottenDNS-LICENSE', 'Soar-LICENSE', 'OpenFlux-LICENSE', 'OpenFluxKey-LICENSE'):
        (license_dir / name).write_bytes(files[name])
    (license_dir / 'DNS-SOURCES.txt').write_bytes(files['SOURCES.txt'])
    print('Verified DNS engines:', item['abi'])
