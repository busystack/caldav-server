"""Build the Ubuntu 26.04 Trivy database from Canonical's vendor OSV snapshot."""
from datetime import datetime, timedelta, timezone
from email.utils import parsedate_to_datetime
import hashlib
import json
import lzma
import re
import subprocess
import tarfile
import urllib.request

OSV = 'https://security-metadata.canonical.com/osv/osv-all.tar.xz'
BUILDER = '8a064435ed27c67866dd1f10396f93b31b7bf368'
SOURCE = 'https://codeload.github.com/aquasecurity/trivy-db/tar.gz/' + BUILDER
SOURCE_SHA = '84a5170eabd472c2f96fe58da2b401e776723ca0bd169511be239d771322dbe7'
GO = 'https://go.dev/dl/go1.27.5.linux-amd64.tar.gz'
GO_SHA = '174b28eaedab04ef98bf14ee72d24122d14f66fcde618c76028b61d9f88fff91'


def download(url, path, expected=None):
    with urllib.request.urlopen(url, timeout=90) as response, path.open('xb') as out:
        modified = response.headers.get('Last-Modified')
        if not response.url.startswith('https://'):
            raise ValueError('Insecure feed or tool redirect')
        while chunk := response.read(1 << 20):
            out.write(chunk)
            if out.tell() > 256 << 20:
                raise ValueError('Oversized scanner input')
        if response.headers.get('Content-Length') and out.tell() != int(response.headers['Content-Length']):
            raise ValueError('Incomplete scanner input')
    with path.open('rb') as stream:
        sha = hashlib.file_digest(stream, 'sha256').hexdigest()
    if expected and sha != expected:
        raise ValueError('Scanner build input checksum mismatch')
    return sha, modified


def build_tool(directory):
    for name, url, sha in [('toolchain', GO, GO_SHA), ('builder', SOURCE, SOURCE_SHA)]:
        archive = directory / name
        download(url, archive, sha)
        with tarfile.open(archive) as source:
            source.extractall(directory, filter='data')
    work = directory / ('trivy-db-' + BUILDER)
    go = directory / 'go/bin/go'
    env = dict(PATH=str(directory / 'go/bin') + ':/usr/bin:/bin', HOME=str(directory), GOMAXPROCS='2',
               GOENV='off', GOTOOLCHAIN='local', GOWORK='off', CGO_ENABLED='0',
               GOPATH=str(directory / 'modules'), GOCACHE=str(directory / 'cache'))
    tool = directory / 'trivy-db'
    subprocess.run([go, 'build', '-mod=readonly', '-trimpath', '-o', tool, './cmd/trivy-db'],
                   cwd=work, env=env, check=True, timeout=1800)
    subprocess.run([go, 'mod', 'verify'], cwd=work, env=env, check=True, timeout=120)
    return tool, env


def fresh(modified, now):
    timestamp = parsedate_to_datetime(modified)
    if not now - timedelta(hours=48) <= timestamp <= now + timedelta(hours=2):
        raise ValueError('Canonical OSV snapshot is stale or future dated')
    return timestamp


def patches(entry):
    """Conservatively treat every open OSV range as affected, including pending triage."""
    if entry.get('withdrawn'):
        return None
    cve = entry['id'].removeprefix('UBUNTU-')
    if not re.fullmatch(r'CVE-[0-9]{4}-[0-9]+', cve):
        raise ValueError('Unrecognized Canonical CVE identifier')
    packages = {}
    for item in entry.get('affected', []):
        package = item['package']
        if package['ecosystem'] not in ('Ubuntu:26.04:LTS', 'Ubuntu:26.04'):
            continue
        ranges = item.get('ranges', [])
        if len(ranges) != 1 or ranges[0]['type'] != 'ECOSYSTEM':
            raise ValueError('Unexpected Ubuntu version range for ' + cve)
        events = ranges[0]['events']
        if not (len(events) in (1, 2) and events[0] == {'introduced': '0'}
                and (len(events) == 1 or (set(events[1]) == {'fixed'} and events[1]['fixed']))):
            raise ValueError('Unexpected Ubuntu version events for ' + cve)
        name = package['name']
        if name in packages:
            raise ValueError('Duplicate Ubuntu package range for ' + cve)
        packages[name] = {'resolute': {'Status': 'released' if len(events) == 2 else 'needed',
                                       'Note': events[-1].get('fixed', '')}}
    if not packages:
        return None
    priorities = [s['score'] for s in entry.get('severity', []) if s['type'] == 'Ubuntu']
    if len(priorities) != 1:
        raise ValueError('Missing or ambiguous Ubuntu priority for ' + cve)
    return {'Candidate': cve, 'Priority': priorities[0], 'description': entry.get('details', ''),
            'Patches': packages, 'References': ['https://ubuntu.com/security/' + cve]}


def convert(archive, directory):
    dest = directory / 'vuln-list/ubuntu'
    dest.mkdir(parents=True)
    count = total = pairs = 0
    # Stream data without extracting any untrusted archive paths.
    with lzma.open(archive) as stream, tarfile.open(fileobj=stream, mode='r|', bufsize=65536) as source:
        for member in source:
            if not member.isfile() or not member.name.startswith('osv/cve/'):
                continue
            if member.size > 64 << 20:
                raise ValueError('Oversized Ubuntu vulnerability entry')
            total += 1
            record = patches(json.load(source.extractfile(member)))
            if record:
                with (dest / (record['Candidate'] + '.json')).open('x') as target:
                    json.dump(record, target)
                count += 1
                pairs += len(record['Patches'])
        # Force XZ integrity verification even if the TAR reader stopped at padding.
        while remaining := stream.read(1 << 20):
            if remaining.strip(b'\x00'):
                raise ValueError('Unexpected trailing vendor data')
    # 2027-01-01 full release inventory contained 74,237 records, with
    # over 24,400 applicable CVEs and 169,960 source package pairs.
    if total < 74000 or count < 24000 or pairs < 169000:
        raise ValueError(f'Incomplete Ubuntu feed ({total} records, {count} CVEs, {pairs} packages)')
    return {'total': total, 'cves': count, 'sourcePackagePairs': pairs}


def prepare(directory, os_info):
    if os_info.get('Family') != 'ubuntu' or os_info.get('Name') != '26.04':
        raise ValueError('No Canonical adapter for this image OS')
    directory.mkdir()
    archive = directory / 'osv.tar.xz'
    sha, published = download(OSV, archive)
    fresh(published, datetime.now(timezone.utc))
    stats = convert(archive, directory)
    tool, env = build_tool(directory)
    db = directory / 'db'
    db.mkdir()
    subprocess.run([tool, 'build', '--only-update', 'ubuntu', '--cache-dir', directory,
                    '--output-dir', db], cwd=directory, env=env, check=True, timeout=300)
    fresh(published, datetime.now(timezone.utc))
    return {**stats, 'url': OSV, 'published': published, 'sha256': sha,
            'builder': BUILDER, 'sourceSha256': SOURCE_SHA, 'toolchainSha256': GO_SHA}
