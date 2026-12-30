#!/usr/bin/env python3
"""Inspect source, executable JAR and final image license delivery; no feed or network bypass."""
import argparse
import importlib.util
from datetime import datetime, timezone
import hashlib
import io
import json
from pathlib import Path
import subprocess
import sys
import tarfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
APACHE_SHA = 'cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30'
DOCUMENTS = ('LICENSE', 'NOTICE', 'THIRD-PARTY-NOTICES')
sys.path.insert(0, str(Path(__file__).resolve().parent))
import release_version as versions


def inspect_jar(path, version=None):
    version = version or versions.resolve(ROOT)
    with zipfile.ZipFile(path) as jar:
        manifest = dict(line.split(': ', 1) for line in jar.read('META-INF/MANIFEST.MF').decode().splitlines() if ': ' in line)
        assert manifest.get('Implementation-Version') == version, 'JAR implementation version differs from release'
        coordinates = dict(line.split('=', 1) for line in jar.read('META-INF/maven/org.busystack/caldav-server/pom.properties').decode().splitlines() if '=' in line and not line.startswith('#'))
        assert coordinates.get('version') == version, 'JAR Maven version differs from release'
        for name in DOCUMENTS:
            assert jar.read('META-INF/' + name) == (ROOT / name).read_bytes(), 'JAR missing/different ' + name
        assert jar.read('META-INF/licenses/ical4j-parser-BSD-3-Clause.txt') == (ROOT / 'src/main/resources/META-INF/licenses/ical4j-parser-BSD-3-Clause.txt').read_bytes()
        assert b'Spring' in jar.read('META-INF/licenses/spring-derived-schemas.txt')
        assert b'allow-sync-depth-one: false' in jar.read('BOOT-INF/classes/application.yaml'), 'Executable JAR default differs from strict synchronization default'
        assert b'repair-local-observance-until: false' in jar.read('BOOT-INF/classes/application.yaml'), 'Executable JAR must reject invalid local observance boundaries by default'
        for name in ('asm-9.7.1-copyright-and-license.txt','logback-LICENSE.txt','EPL-2.0.txt','LGPL-2.1.txt'):
            assert jar.read('META-INF/licenses/'+name)==(ROOT/'licenses'/name).read_bytes()
        bom = json.loads(jar.read('META-INF/sbom/application.cdx.json'))
        assert bom['metadata']['component'].get('version') == version, 'Project SBOM version differs from release'
        project_licenses = bom['metadata']['component']['licenses']
        assert isinstance(project_licenses,list) and len(project_licenses)==1 and set(project_licenses[0])=={'license'}, 'Project SBOM license is incorrect'
        project_license = project_licenses[0]['license']
        assert isinstance(project_license,dict) and set(project_license) in ({'id'},{'id','url'}) and project_license.get('id')=='Apache-2.0', 'Project SBOM license is incorrect'
        if 'url' in project_license:
            assert project_license['url'] in ('https://www.apache.org/licenses/LICENSE-2.0','https://www.apache.org/licenses/LICENSE-2.0.txt'), 'Project SBOM license URL is incorrect'
        session=[c for c in bom['components'] if c.get('group')=='org.springframework.session']
        assert len(session)==2 and all(c['version']=='4.1.1' for c in session)
        assert all(any(l.get('license',{}).get('name')=='Broadcom Foundation License' for l in c['licenses']) for c in session), 'Original upstream POM metadata must remain traceable; do not silently relabel components'
        dependencies = []
        for name in jar.namelist():
            if not name.startswith('BOOT-INF/lib/') or not name.endswith('.jar'):
                continue
            with zipfile.ZipFile(io.BytesIO(jar.read(name))) as nested:
                notices = {n: hashlib.sha256(nested.read(n)).hexdigest() for n in nested.namelist() if not n.endswith('/') and n.upper().split('/')[-1].startswith(('LICENSE','NOTICE','COPYING','COPYRIGHT'))}
            dependencies.append({'artifact': name.split('/')[-1], 'deliveredLicenseAndNoticeFiles': notices})
        assert any(d['artifact'] == 'spring-session-core-4.1.1.jar' and d['deliveredLicenseAndNoticeFiles'] for d in dependencies)
        assert any(d['artifact'] == 'spring-session-jdbc-4.1.1.jar' and d['deliveredLicenseAndNoticeFiles'] for d in dependencies)
        return {'projectVersion': version, 'projectLicense': project_licenses, 'jarSha256': hashlib.sha256(Path(path).read_bytes()).hexdigest(), 'runtimeComponents': len(bom['components']), 'nestedArtifacts': dependencies}


def inspect_image(image, expected_jar_sha, revision, version):
    config = json.loads(subprocess.check_output(['docker', 'image', 'inspect', image], text=True))[0]
    labels = config['Config']['Labels'] or {}
    assert labels.get('org.opencontainers.image.version') == version, 'Image version differs from release'
    assert labels.get('org.opencontainers.image.licenses') == 'Apache-2.0'
    assert labels.get('org.opencontainers.image.source') == 'https://github.com/busystack/caldav-server'
    assert labels.get('org.opencontainers.image.revision') == revision, 'Image source revision differs from qualified revision'
    for name in DOCUMENTS:
        data = subprocess.check_output(['docker','run','--rm','--entrypoint','cat',image,'/opt/busystack/licenses/'+name])
        assert data == (ROOT/name).read_bytes(), 'Image missing/different ' + name
    checksum = subprocess.check_output(['docker','run','--rm','--entrypoint','sha256sum',image,'/opt/busystack/application.jar'],text=True).split()[0]
    assert checksum == expected_jar_sha, 'Host/container executable JAR bytes differ'
    subprocess.run(['docker','run','--rm','--entrypoint','sh',image,'-ec', 'test -r /opt/java/openjdk/legal/java.base/LICENSE; test -r /opt/java/openjdk/legal/java.base/ASSEMBLY_EXCEPTION; test -r /usr/share/doc/base-files/copyright; test -r /opt/busystack/licenses/runtime-dependency-inventory.json'],check=True)
    return {'id':config['Id'], 'labels':labels,'jarSha256':checksum, 'jdkLegalDirectory':'/opt/java/openjdk/legal','osLicenseDirectory':'/usr/share/doc'}


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--jar')
    parser.add_argument('--image',required=True)
    parser.add_argument('--revision',default=None)
    parser.add_argument('--output',default=str(ROOT/'target/qualification/distribution.json'))
    args=parser.parse_args()
    revision=args.revision or subprocess.check_output(['git','rev-parse','HEAD'],cwd=ROOT,text=True).strip()
    version = versions.resolve(ROOT, source=revision)
    args.jar = args.jar or str(ROOT / 'target' / versions.jar_name(version))
    report={'recordedAt':datetime.now(timezone.utc).isoformat(), 'sourceRevision':revision,'status':'error'}
    try:
        assert hashlib.sha256((ROOT/'LICENSE').read_bytes()).hexdigest()==APACHE_SHA, 'Project LICENSE must be the unmodified official Apache text'
        source=subprocess.check_output(['git','archive','--format=tar',revision],cwd=ROOT)
        with tarfile.open(fileobj=io.BytesIO(source)) as archive:
            for name in DOCUMENTS:
                assert archive.extractfile(name).read()==(ROOT/name).read_bytes(), 'Source archive missing/different '+name
        report['sourceArchiveSha256']=hashlib.sha256(source).hexdigest()
        spec = importlib.util.spec_from_file_location('integrity', ROOT / 'scripts/verify-dependency-integrity.py')
        integrity = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(integrity)
        integrity.source()
        integrity.inspect(args.jar)
        report.update(inspect_jar(args.jar, version))
        report['image']=inspect_image(args.image,report['jarSha256'],revision,version)
        report['status']='passed'
    except (AssertionError,OSError,KeyError,ValueError,subprocess.CalledProcessError) as error:
        report['error']=str(error)
    destination=Path(args.output); destination.parent.mkdir(parents=True,exist_ok=True)
    destination.write_text(json.dumps(report,sort_keys=True,indent=2)+'\n')
    print(json.dumps({k:v for k,v in report.items() if k!='nestedArtifacts'},sort_keys=True))
    return 0 if report['status']=='passed' else 1

if __name__=='__main__':
    sys.exit(main())
