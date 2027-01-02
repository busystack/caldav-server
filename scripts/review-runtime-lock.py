#!/usr/bin/env python3
"""Propose dependency-lock updates for review. Never rewrite the accepted lock in CI."""
import hashlib
import io
import json
import os
from pathlib import Path
import subprocess
import zipfile

root = Path(__file__).resolve().parents[1]
old = json.loads((root / 'qualification/distribution/runtime-artifacts.json').read_text())
cache = Path(os.environ['BUSYSTACK_DAV_CACHE']).resolve()
central = 'https://repo.maven.apache.org/maven2/'


def download(url):
    return subprocess.check_output(['curl', '--fail', '--silent', '--show-error',
                                    '--retry', '3', '--max-time', '90', url])


def digest(data):
    return hashlib.sha256(data).hexdigest()


def review(name, info):
    print('LOCK-REVIEW ' + json.dumps([name, info], separators=(',', ':')))


with zipfile.ZipFile(next((root / 'target').glob('caldav-server-*.jar'))) as jar:
    sbom = json.loads(jar.read('META-INF/sbom/application.cdx.json'))
    for item in sbom['components']:
        if item.get('group') == 'org.springframework.session':
            print('Spring Session metadata', item['version'], item['licenses'])
    entries = {Path(n).name: n for n in jar.namelist() if n.startswith('BOOT-INF/lib/') and n.endswith('.jar')}
    for name in sorted(old['artifacts'].keys() - entries.keys()):
        review(name, None)
    for name, path in sorted(entries.items()):
        candidate = digest(jar.read(path))
        if name.startswith('dav-server-common-'):
            assert old['artifacts'][name]['sha256'] == candidate
            continue
        matches = list(cache.rglob(name))
        if name.startswith('spring-boot-jarmode-tools-'):
            # Included as a resource of the Boot repackager rather than a project dependency.
            release = name.removeprefix('spring-boot-jarmode-tools-').removesuffix('.jar')
            url = central + f'org/springframework/boot/spring-boot-jarmode-tools/{release}/{name}'
        else:
            assert len(matches) == 1, name
            url = central + matches[0].relative_to(cache).as_posix()
        actual = digest(download(url))
        assert candidate == actual, name
        info = {'sha256': actual, 'url': url}
        if old['artifacts'].get(name) != info:
            review(name, info)
    version = next(c['version'] for c in sbom['components']
                   if c.get('group') == 'org.springframework.boot' and c['name'] == 'spring-boot')
    url = central + f'org/springframework/boot/spring-boot-loader/{version}/spring-boot-loader-{version}.jar'
    loader = download(url)
    review('loader', {'sha256': digest(loader), 'url': url})
    names = {n for n in jar.namelist() if n.endswith('.class') and not n.startswith('BOOT-INF/')}
    with zipfile.ZipFile(io.BytesIO(loader)) as official:
        for name in sorted(names):
            assert jar.read(name) == official.read(name), name
            value = digest(official.read(name))
            if value != old['executableLoader']['classes'].get(name):
                review(name, value)
    for name in sorted(old['executableLoader']['classes'].keys() - names):
        review(name, None)
    print('Reviewed all runtime dependencies and loader classes')
