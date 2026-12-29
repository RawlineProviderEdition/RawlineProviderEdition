"""Download a pinned native archive: its release asset, or the Actions artifact of the run that built it."""
import hashlib
import io
import json
import os
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

ARTIFACT = 'https://api.github.com/repos/ttrroyy/RawlineMobile/actions/artifacts/%d/zip'


def read(request):
    with urllib.request.urlopen(request, timeout=120) as response:
        return response.read()


def artifact_files(item):
    """Files of the artifact, checked against the digest pinned in the lock."""
    pin = item['artifact']
    token = os.environ.get('GITHUB_TOKEN') or os.environ.get('GH_TOKEN')
    assert token, 'Artifact %d of %s needs GITHUB_TOKEN' % (pin['id'], item['name'])
    request = urllib.request.Request(ARTIFACT % pin['id'], headers={'Accept': 'application/vnd.github+json'})
    # Unredirected: the storage behind the redirect refuses a request that carries this header.
    request.add_unredirected_header('Authorization', 'Bearer ' + token)
    data = read(request)
    assert hashlib.sha256(data).hexdigest() == pin['sha256'], 'Artifact checksum mismatch: ' + item['name']
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        names = archive.namelist()
        assert len(names) == len(set(names)) and not any('/' in name or '\\' in name for name in names)
        return {name: archive.read(name) for name in names}


def fetch(item):
    """(archive bytes, None), or (None, files) for an artifact that holds the files themselves."""
    # Archives a workflow has just built (csqtt-compat.yml) are taken from its folder.
    local = next(Path('native-artifacts').glob('**/' + item['name']), None)
    try:
        archive = local.read_bytes() if local else read(item['url'])
    except (urllib.error.URLError, TimeoutError) as error:
        if 'artifact' not in item:
            raise
        print('%s: %s, taking the Actions artifact' % (item['name'], error))
        files = artifact_files(item)
        if item['name'] not in files:
            return None, files
        archive = files[item['name']]
    assert hashlib.sha256(archive).hexdigest() == item['sha256'], 'Archive checksum mismatch: ' + item['name']
    return archive, None
