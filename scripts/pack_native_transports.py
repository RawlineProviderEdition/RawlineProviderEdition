"""Pack the verified clients of deployment/carriers and their licenses into native/ (called by import_native_transports.py)."""
import hashlib
import json
import lzma
import shutil
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

root = Path(__file__).resolve().parent.parent
native = root / 'native'
# Built from source in the Android build action.
BUILT = {'libqwdtt.so', 'libfreeturn.so', 'libolcrtc.so', 'libcsqtt26.so'}
BUILT_LICENSES = {'qWDTT-SOURCES.txt', 'FreeTurn-LICENSE', 'FreeTurn-SOURCES.txt', 'OLCRTC-LICENSE', 'olcRTC-SOURCES.txt',
                  'CSQTT26-LICENSE', 'CSQTT26-SOURCES.txt'}
jobs = []
for source in sorted((root / 'deployment/carriers').glob('*/*.so')):
    if source.name not in BUILT:
        jobs.append((source, f'{source.parent.name}/{source.name}'))
for source in sorted((root / 'app/src/main/assets/carrier-licenses').glob('*/*')):
    if source.name not in BUILT_LICENSES:
        jobs.append((source, f'licenses/{source.parent.name}/{source.name}'))
assert jobs, 'Nothing to pack'


def pack(job):
    source, name = job
    data = source.read_bytes()
    target = native / (name + '.xz' if name.endswith('.so') else name)
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes(lzma.compress(data, preset=9) if name.endswith('.so') else data)
    return name, hashlib.sha256(data).hexdigest()


shutil.rmtree(native, ignore_errors=True)
with ThreadPoolExecutor(4) as pool:
    files = dict(pool.map(pack, jobs))
lock = (root / 'native-transports.lock.json').read_bytes().replace(b'\r\n', b'\n')
(native / 'manifest.json').write_text(json.dumps({'lock': hashlib.sha256(lock).hexdigest(), 'files': files}, indent=1) + '\n', newline='\n')
print('Packed', len(files), 'files')
