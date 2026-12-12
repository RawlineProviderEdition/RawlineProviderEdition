"""Install one new outbound with the release's cascade-exit.sh. Secrets arrive only on stdin."""
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import contextlib
import shutil

@contextlib.contextmanager
def staging():
    path = Path('/etc') / ('.mrtt-exit.' + secrets.token_hex(4))
    path.mkdir(mode=0o700)
    try:
        yield str(path)
    finally:
        shutil.rmtree(path)

def exits(**data):
    result = subprocess.run(['/usr/local/bin/mrtt-server', '--exits'], input=json.dumps(data),
                            capture_output=True, text=True, timeout=15, check=True)
    state = json.loads(result.stdout)
    if state.get('error'):
        raise ValueError('exits')
    return state

def install(stream):
    os.umask(0o077)
    request = json.loads(stream.readline(2**20))
    host, name = request['host'].strip(), request['name'].strip()
    if not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9.-]{0,252}', host) or not 1 <= len(name.encode()) <= 128:
        sys.exit('Проверьте название и адрес исходящего')
    folder = Path('/etc/mrtt-exit')
    state = exits(op='get')
    if state.get('outbound_version', 0) < 1:
        sys.exit('Обновите сервер MRTT до 2.4')
    route = secrets.token_hex(16)
    key = route[:8]
    if (folder / key).exists() or any(item['id'] == key for item in state.get('exits') or []):
        sys.exit('Идентификатор выхода занят')
    with staging() as tmp:
        stage = Path(tmp)
        script = stage / 'cascade-exit.sh'
        script.write_text(request['script'])
        secret = request['secret']
        if request['kind'] == 'mrtt':
            port = int(request['port'])
            if not 1 <= port <= 65535 or not 1 <= len(secret.encode()) <= 128 or re.search(r'[|\s\x00-\x1f]', secret):
                sys.exit('Проверьте порт и пароль MRTT')
            size = int(request['size'])
            if not 0 < size < 32*1024*1024:
                raise ValueError('size')
            binary = stream.read(size)
            if not binary or hashlib.sha256(binary).hexdigest() != request['digest']:
                sys.exit('Контрольная сумма клиента MRTT не совпала')
            (stage / 'client').write_bytes(binary)
            (stage / 'client').chmod(0o700)
            (stage / 'password').write_text(secret)
            kind = 'mrtt'
            args = ['install', key, tmp, host + ':' + str(port), 'mrtt-exit-' + route]
        else:
            outbound = json.loads(secret)
            kind = {'vless':'vless', 'hysteria':'hy2', 'masque':'warp'}.get(outbound.get('protocol'))
            if not kind:
                sys.exit('Укажите один исходящий Xray с протоколом vless, hysteria или masque')
            (stage / 'outbound.json').write_text(json.dumps(outbound))
            args = ['install-xray', key, tmp]
        def cascade(options):
            return subprocess.run(['bash', str(script)] + options, capture_output=True, text=True, check=True)
        result = cascade(args)
        try:
            table = int(re.search(r'^EXIT_TABLE (2[0-9]{3})$', result.stdout, re.M)[1])
            record = dict(id=key, name=name, host=host, table=table, kind=kind)
            if exits(op='upsert', record=record).get('status') != 'ok':
                raise ValueError('upsert')
        except Exception:
            # A lost reply can follow a committed write. Never tear down a registered node.
            if not any(item['id'] == key for item in exits(op='get').get('exits') or []):
                cascade(['remove', key])
                raise
        print(json.dumps(record))

if __name__ == '__main__':
    try:
        install(sys.stdin.buffer)
    except Exception:
        sys.exit('Не удалось создать исходящее. Проверьте конфигурацию, версию сервера и состояние служб MRTT.')
