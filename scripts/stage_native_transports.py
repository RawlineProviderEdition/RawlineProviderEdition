"""Unpack the native clients kept in native/ and check that they match their pinned sources."""
import hashlib
import json
import lzma
import os
from pathlib import Path

root = Path(__file__).resolve().parent.parent
native = root / 'native'


def digest(path):
    return hashlib.sha256(path.read_bytes().replace(b'\r\n', b'\n')).hexdigest()


def target_abis():
    raw = os.environ.get('RAWLINE_ABIS', 'arm64-v8a,armeabi-v7a').strip()
    if not raw or raw.lower() == 'all':
        return {'arm64-v8a', 'armeabi-v7a', 'x86_64'}
    return {item.strip() for item in raw.split(',') if item.strip()}


TARGET_ABIS = target_abis()
lock = json.loads((root / 'native-transports.lock.json').read_text(encoding='utf-8'))
manifest = json.loads((native / 'manifest.json').read_text(encoding='utf-8'))
properties = dict(line.split('=', 1) for line in (root / 'nb4a.properties').read_text().splitlines() if '=' in line)

assert manifest['lock'] == digest(root / 'native-transports.lock.json'), 'The lock changed: run scripts/import_native_transports.py'
assert lock['core_commit'] == properties['THRONE_CORE_REF'].strip(), 'Update the transport lock for the new core pin'

# A changed or added source needs a rebuilt client, never an old binary under a new source.
groups = {'transports': lock, **{name: lock[name] for name in (
    'secure_socks', 'csqtt_compat', 'csqttr', 'mrtt', 'sstp', 'aivpn', 'dns_engines')}}
for name, group in groups.items():
    for path, expected in group['inputs'].items():
        assert digest(root / path) == expected, f'Rebuild {name} after changing {path}'

sources = {
    'sstp': [p for p in (root / 'carriers/sstp').rglob('*') if p.is_file() and (p.suffix in {'.go', '.mod', '.sum'} or p.name == 'LICENSE')],
    'aivpn': [*(root / 'carriers/aivpn').glob('*'), *(root / 'carriers/s3bypass').glob('*.go')],
    'dns_engines': [p for folder in ('cottendns', 'masterdns', 'soar', 'openflux', 'openfluxkey') for p in (root / 'carriers' / folder).rglob('*') if p.suffix in {'.go', '.patch', '.py'}],
}
for name, paths in sources.items():
    pinned = {path for path in lock[name]['inputs'] if path.startswith('carriers/')}
    assert {p.relative_to(root).as_posix() for p in paths} == pinned, f'Rebuild {name} after adding or removing source files'

staged = 0
for name, expected in manifest['files'].items():
    binary = name.endswith('.so')
    abi = name.split('/', 1)[0] if binary else name.split('/', 2)[1]
    if abi not in TARGET_ABIS:
        continue
    data = lzma.decompress((native / (name + '.xz')).read_bytes()) if binary else (native / name).read_bytes()
    assert hashlib.sha256(data).hexdigest() == expected, 'Checksum mismatch: ' + name
    output = root / 'deployment/carriers' / name if binary else root / 'app/src/main/assets/carrier-licenses' / name.split('/', 1)[1]
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_bytes(data)
    staged += 1

print('Staged', staged, 'native files from native/ for ABIs:', ','.join(sorted(TARGET_ABIS)))
