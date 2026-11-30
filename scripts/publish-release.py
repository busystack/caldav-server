#!/usr/bin/env python3
"""Explicit tested-artifact promotion. Stage first; publish only the verified staged assets."""
import argparse
import base64
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import posixpath
import re
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request
import sys
sys.path.insert(0, str(Path(__file__).resolve().parent))
import release_version as versions

ROOT = Path(__file__).resolve().parents[1]
REPO = 'busystack/caldav-server'
REGISTRY = 'ghcr.io/' + REPO
REQUIRED = {'release-tools', 'application', 'dependency-audit'}
ATTESTATION_ATTEMPTS = 60
ATTESTATION_RETRY_SECONDS = 5


def module(name, filename):
    spec = importlib.util.spec_from_file_location(name, ROOT / 'scripts' / filename)
    result = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(result)
    return result


candidate = module('candidate', 'release-candidate.py')
bundle = module('bundle', 'release-bundle.py')


def command(*args):
    return subprocess.check_output(list(args), text=True).strip()


def api(path, missing=False, method='GET', fields=None):
    arguments = ['gh', 'api', '--method', method, path]
    for key, value in (fields or {}).items():
        # --raw-field serializes every value as a JSON string.  Use gh's typed
        # field form for booleans/numbers required by REST request schemas.
        typed = isinstance(value, (bool, int))
        encoded = str(value).lower() if isinstance(value, bool) else str(value)
        arguments += ['-F' if typed else '-f', f'{key}={encoded}']
    result = subprocess.run(arguments, capture_output=True, text=True)
    if result.returncode:
        if missing and '(HTTP 404)' in result.stderr:
            return None
        raise RuntimeError('GitHub API failed: ' + path + ': ' + result.stderr[:500])
    return json.loads(result.stdout) if result.stdout else None


def release_for_tag(tag):
    # The by-tag endpoint returns published releases only. Listings include drafts
    # for this job's contents:write token, allowing interrupted uploads to resume.
    matches = []
    page = 1
    while True:
        releases = api(f'repos/{REPO}/releases?per_page=100&page={page}')
        matches.extend(release for release in releases if release['tag_name'] == tag)
        if len(releases) < 100:
            break
        page += 1
    assert len(matches) <= 1, 'Ambiguous release tag'
    return matches[0] if matches else None


def create_draft_release(tag, source_sha, version, notes):
    """Create a draft and retain its API identity without a draft-list race."""
    release = api(f'repos/{REPO}/releases', method='POST', fields={
        'tag_name': tag,
        'target_commitish': source_sha,
        'name': 'BusyStack CalDAV Server ' + version,
        'body': notes,
        'draft': True,
        'prerelease': False,
        'generate_release_notes': False,
    })
    assert release and release['tag_name'] == tag, 'Created draft release has the wrong tag'
    assert release['draft'], 'Created release is not a draft'
    assert not release['prerelease'], 'Created release is unexpectedly a prerelease'
    assert (release.get('body') or '').strip() == notes.strip(), 'Created draft release notes changed'
    return release


def verify_release_attestation(tag):
    """Wait briefly for GitHub's signed immutable-release attestation.

    GitHub creates this service-side attestation after publication. It is not
    necessarily queryable in the same second that a draft becomes immutable;
    retry only that documented visibility race and fail all other CLI errors.
    """
    arguments = ['gh', 'release', 'verify', tag, '--repo', REPO, '--format', 'json']
    last_error = ''
    for attempt in range(ATTESTATION_ATTEMPTS):
        result = subprocess.run(arguments, capture_output=True, text=True)
        if result.returncode == 0:
            return json.loads(result.stdout)
        last_error = ((result.stderr or '') + (result.stdout or '')).strip()
        if 'no attestations for tag ' not in last_error:
            raise RuntimeError('Release attestation verification failed: ' + last_error[:500])
        if attempt + 1 < ATTESTATION_ATTEMPTS:
            time.sleep(ATTESTATION_RETRY_SECONDS)
    raise RuntimeError('Release attestation did not become available within '
                       + str(ATTESTATION_ATTEMPTS * ATTESTATION_RETRY_SECONDS)
                       + ' seconds: ' + last_error[:500])


def verify_source(source_sha, controller_sha, phase):
    assert phase in ('stage', 'publish'), 'Invalid release phase'
    assert re.fullmatch(r'[0-9a-f]{40}', source_sha), 'Invalid source SHA'
    head = command('git', '-C', str(ROOT), 'rev-parse', 'HEAD')
    assert head == controller_sha, 'Dispatch/controller mismatch'
    if phase == 'stage':
        assert source_sha == head, 'Staging requires the current verified main commit'
    else:
        ancestry = subprocess.run(['git', '-C', str(ROOT), 'merge-base', '--is-ancestor', source_sha, head], capture_output=True)
        assert ancestry.returncode == 0, 'Release source must belong to trusted main history'


def source_bytes(sha, filename):
    return subprocess.check_output(['git', '-C', str(ROOT), 'show', f'{sha}:{filename}'])


def verification(run, jobs, sha):
    assert run['repository']['full_name'] == REPO and run['head_repository']['full_name'] == REPO, 'Wrong repository'
    assert run['path'] == '.github/workflows/ci.yml' and run['name'] == 'verify', 'Wrong verification workflow'
    assert run['status'] == 'completed' and run['conclusion'] == 'success', 'Verification not successful'
    assert run['head_sha'] == sha, 'Wrong verification SHA'
    assert run['head_branch'] == 'main' and run['event'] in ('push', 'workflow_dispatch'), 'Untrusted verification source'
    by_name = {job['name']: job for job in jobs}
    assert REQUIRED <= by_name.keys(), 'Missing required job'
    assert all(by_name[name]['status'] == 'completed' and by_name[name]['conclusion'] == 'success' for name in REQUIRED), 'Required job failed/incomplete'


def verify_run(run_id, sha):
    run = api(f'repos/{REPO}/actions/runs/{run_id}')
    jobs = []
    page = 1
    while True:
        data = api(f'repos/{REPO}/actions/runs/{run_id}/attempts/{run["run_attempt"]}/jobs?per_page=100&page={page}')
        jobs.extend(data['jobs'])
        if len(data['jobs']) < 100:
            break
        page += 1
    verification(run, jobs, sha)
    return run


def download(run_id, name, destination):
    data = api(f'repos/{REPO}/actions/runs/{run_id}/artifacts?per_page=100')
    matches = [item for item in data['artifacts'] if item['name'] == name and not item['expired']]
    assert len(matches) == 1, 'Missing/ambiguous artifact: ' + name
    subprocess.run(['gh', 'run', 'download', str(run_id), '--repo', REPO, '--name', name, '--dir', str(destination)], check=True)


def registry_headers(anonymous=False, actions='pull'):
    # Documented OCI distribution authentication. Never print the registry bearer token.
    query = urllib.parse.urlencode({'service': 'ghcr.io', 'scope': 'repository:' + REPO + ':' + actions})
    headers = {}
    if not anonymous:
        credential = os.environ['GITHUB_ACTOR'] + ':' + os.environ['GH_TOKEN']
        headers['Authorization'] = 'Basic ' + base64.b64encode(credential.encode()).decode()
    token_request = urllib.request.Request('https://ghcr.io/token?' + query, headers=headers)
    with urllib.request.urlopen(token_request, timeout=60) as response:
        token = json.load(response)['token']
    return {'Authorization': 'Bearer ' + token,
               'Accept': 'application/vnd.docker.distribution.manifest.v2+json, application/vnd.oci.image.manifest.v1+json, application/vnd.oci.image.index.v1+json, application/vnd.docker.distribution.manifest.list.v2+json'}


def manifest_digest(tag, anonymous=False):
    headers = registry_headers(anonymous=anonymous)
    try:
        request = urllib.request.Request('https://ghcr.io/v2/' + REPO + '/manifests/' + tag, headers=headers)
        with urllib.request.urlopen(request, timeout=60) as response:
            digest = response.headers['Docker-Content-Digest']
            assert re.fullmatch(r'sha256:[0-9a-f]{64}', digest)
            return digest
    except urllib.error.HTTPError as error:
        if error.code == 404:
            return None
        raise


def promote_manifest(digest, version):
    """Attach the final tag to the exact staged bytes, without a Docker re-export."""
    versions.stable(version)
    assert re.fullmatch(r'sha256:[0-9a-f]{64}', digest), 'Invalid staged registry digest'
    existing = manifest_digest(version)
    matching_version(existing, digest)
    if existing is not None:
        return
    headers = registry_headers(actions='pull,push')
    base = 'https://ghcr.io/v2/' + REPO + '/manifests/'
    with urllib.request.urlopen(urllib.request.Request(base + digest, headers=headers), timeout=60) as response:
        data = response.read()
        media_type = response.headers['Content-Type'].split(';', 1)[0]
        assert media_type in headers['Accept'].split(', '), 'Unsupported staged manifest media type'
        assert response.headers['Docker-Content-Digest'] == digest, 'Staged manifest response digest changed'
    assert 'sha256:' + hashlib.sha256(data).hexdigest() == digest, 'Staged manifest bytes do not match digest'
    assert json.loads(data)['mediaType'] == media_type, 'Staged manifest media type differs'
    # Check again after the download; never replace a conflicting version tag.
    existing = manifest_digest(version)
    matching_version(existing, digest)
    if existing is not None:
        return
    request = urllib.request.Request(base + version, data=data, method='PUT',
                                     headers={**headers, 'Content-Type': media_type})
    with urllib.request.urlopen(request, timeout=60) as response:
        assert response.headers['Docker-Content-Digest'] == digest, 'Promoted registry digest changed'
    assert manifest_digest(version) == digest, 'Final tag differs from staged registry manifest'


def remote_image_matches(record, digest):
    remote = json.loads(command('docker', 'manifest', 'inspect', REGISTRY + '@' + digest))
    if 'manifests' in remote:
        runtime = []
        for item in remote['manifests']:
            if item.get('annotations', {}).get('vnd.docker.reference.type') == 'attestation-manifest':
                continue
            assert item.get('platform') == {'architecture': 'amd64', 'os': 'linux'}, 'Unqualified registry platform'
            runtime.append(item)
        assert len(runtime) == 1, 'Expected exactly one Linux AMD64 runtime manifest'
        remote = json.loads(command('docker', 'manifest', 'inspect', REGISTRY + '@' + runtime[0]['digest']))
    assert remote['config']['digest'] == record['imageConfigDigest'], 'Conflicting stage image configuration'


def matching_version(existing, expected):
    assert existing is None or existing == expected, 'Conflicting existing version; refusing overwrite'


def candidate_version(version, value):
    return versions.candidate_tag(version, value)


def release_notes(sha, version):
    versions.resolve(ROOT, source=sha, requested=version)
    notes = source_bytes(sha, f'docs/releases/{version}.md').decode()
    def source_link(match):
        path = posixpath.normpath('docs/releases/' + match.group(1))
        assert not path.startswith('../'), 'Release documentation link escapes repository'
        return '](https://github.com/' + REPO + '/blob/' + sha + '/' + path + ')'
    return re.sub(r'\]\((\.{1,2}/[^)]+)\)', source_link, notes)


def journal(path, operation, details):
    record = {'operation': operation, **details}
    with Path(path).open('a') as output:
        output.write(json.dumps(record, sort_keys=True) + '\n')
    print(json.dumps(record, sort_keys=True), flush=True)


def check_release(sha, version):
    tag = api(f'repos/{REPO}/git/ref/tags/{versions.tag(version)}', missing=True)
    if tag:
        target = tag['object']
        if target['type'] == 'tag':
            target = api(f'repos/{REPO}/git/tags/{target["sha"]}')['object']
        assert target['type'] == 'commit' and target['sha'] == sha, 'Conflicting tag'
    release = release_for_tag(versions.tag(version))
    if release:
        assert tag, 'Release without exact tag'
        if not release['draft']:
            assert release.get('immutable') is True, 'Existing release is not immutable'
    return tag, release


def check_client_receipt(jar_sha, source_sha, version):
    def contents(name):
        return source_bytes(source_sha, name)
    versions.resolve(ROOT, source=source_sha, requested=version)
    receipt = json.loads(contents(versions.receipt_path(version)))
    assert receipt['version'] == version, 'Wrong client qualification version'
    assert receipt['jarSha256'] == jar_sha, 'Client qualification belongs to another executable'
    assert receipt['runtimeInputs'] == {name: hashlib.sha256(contents(name)).hexdigest() for name in ('Dockerfile', 'compose.yaml')}, 'Client qualification runtime inputs changed'
    assert receipt['status'] == 'passed'
    assert set(receipt['clients']) == {'thunderbird-system-vancouver', 'thunderbird-explicit-vancouver', 'thunderbird-explicit-berlin', 'gnome-vancouver'}
    assert all(result['status'] == 'passed' for result in receipt['clients'].values())


def validate_stage(staged, stage, record, run):
    staged = Path(staged)
    assert stage['version'] == record['version'], 'Wrong staged version'
    versions.candidate_tag(record['version'], stage['candidateVersion'])
    assert stage['sourceCommit'] == record['sourceCommit'], 'Wrong staged source'
    assert stage['verificationRun'] == run['id'] and stage['verificationAttempt'] == run['run_attempt'], 'Wrong staged verification attempt'
    assert stage['sourceSnapshotSha256'] == record['files']['source.tar.gz'], 'Wrong staged source snapshot'
    payload = staged / 'assets'
    assert {p.name: candidate.sha256(p) for p in payload.iterdir()} == stage['assets'], 'Staged asset checksum mismatch'
    assert candidate.sha256(staged / 'release-notes.md') == stage['releaseNotesSha256'], 'Staged release notes changed'
    assert (staged / 'release-notes.md').read_text() == release_notes(record['sourceCommit'], record['version']), 'Staged notes differ from qualified source'
    manifest = bundle.validate_assets(payload, record['version'], record['sourceCommit'])
    assert manifest['sourceSnapshotSha256'] == stage['sourceSnapshotSha256']
    assert manifest['container']['registryManifestDigest'] == stage['registryDigest']
    assert manifest['container']['localTestedImageId'] == record['imageId']
    assert manifest['container']['imageConfigDigest'] == record['imageConfigDigest']
    assert manifest['jar']['sha256'] == record['files'][versions.jar_name(record['version'])]
    for name, checksum in manifest['sourceInputs'].items():
        assert hashlib.sha256(source_bytes(record['sourceCommit'], name)).hexdigest() == checksum, 'Unqualified release payload input: ' + name
    assert candidate.sha256(staged / 'installation.json') == stage['installationSha256']
    installation = json.loads((staged / 'installation.json').read_text())
    assert installation['status'] == 'passed'
    assert installation['sourceCommit'] == record['sourceCommit']
    assert installation['version'] == record['version']
    assert installation['jarSha256'] == manifest['jar']['sha256']
    assert installation['deploymentSha256'] == manifest['deployment']['sha256']
    assert installation['registryManifestDigest'] == stage['registryDigest']


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--version', required=True)
    parser.add_argument('--verification-run', type=int, required=True)
    parser.add_argument('--source-sha', required=True)
    parser.add_argument('--phase', choices=['stage', 'publish'], required=True)
    parser.add_argument('--candidate-version', help='Maven version followed by -rc.N, where N is a positive integer')
    parser.add_argument('--stage-run', type=int)
    parser.add_argument('--work', required=True)
    parser.add_argument('--immutability-confirmed', action='store_true')
    args = parser.parse_args()
    args.version = versions.resolve(ROOT, source=args.source_sha, requested=args.version)
    staging = candidate_version(args.version, args.candidate_version) if args.phase == 'stage' else None
    assert os.environ['GITHUB_REPOSITORY'] == REPO
    assert os.environ['GITHUB_REF'] == 'refs/heads/main', 'Dispatch publication from main'
    verify_source(args.source_sha, os.environ['GITHUB_SHA'], args.phase)
    work = Path(args.work)
    work.mkdir(parents=True, exist_ok=False)
    log = work / 'operations.jsonl'
    journal(log, 'controller-and-release-source', {'controllerCommit': os.environ['GITHUB_SHA'], 'sourceCommit': args.source_sha})
    run = verify_run(args.verification_run, args.source_sha)
    artifact_name = f'verified-candidate-{run["id"]}-{run["run_attempt"]}'
    source = work / 'candidate'
    download(run['id'], artifact_name, source)
    record = candidate.validate(source, args.version, args.source_sha)
    assert record['ciRun'] == run['id'] and record['ciAttempt'] == run['run_attempt'] and record['sourceCommit'] == args.source_sha
    check_client_receipt(record['files'][versions.jar_name(args.version)], args.source_sha, args.version)
    check_release(args.source_sha, args.version)
    config = candidate.load_image(source, record)
    loaded_id = config['Id']
    journal(log, 'verified-image-loaded', {'ciImageId': record['imageId'], 'loadedImageId': loaded_id,
                                         'imageConfigDigest': record['imageConfigDigest']})
    if args.phase == 'stage':
        subprocess.run(['docker', 'tag', loaded_id, REGISTRY + ':' + staging], check=True)
        # After the first push the linked package exists; retries never change staged content.
        package = api('orgs/busystack/packages/container/caldav-server', missing=True)
        prior = None
        if package:
            prior = manifest_digest(staging)
            if prior:
                remote_image_matches(record, prior)
        if prior is None:
            subprocess.run(['docker', 'push', REGISTRY + ':' + staging], check=True)
        package = api('orgs/busystack/packages/container/caldav-server')
        assert package['repository']['full_name'] == REPO, 'GHCR package is not associated with this repository'
        digest = manifest_digest(staging)
        assert digest
        remote_image_matches(record, digest)
        journal(log, 'staged-registry-image', {'candidateVersion': staging, 'digest': digest, 'imageId': record['imageId'], 'packageVisibility': package['visibility'], 'repository': package['repository']['full_name']})
        matching_version(manifest_digest(args.version), digest)
        payload = work / 'assets'
        manifest = bundle.build(source, digest, payload)
        # This helper extracts and exercises the exact archive, with no checkout mounts.
        subprocess.run(['python3', str(ROOT / 'scripts/verify-installation-bundle.py'), '--assets', str(payload), '--output', str(work / 'installation.json')], check=True)
        notes = work / 'release-notes.md'
        notes.write_text(release_notes(args.source_sha, args.version))
        candidate.write_json(work / 'stage.json', {'version': args.version, 'sourceSnapshotSha256': record['files']['source.tar.gz'],
                             'releaseNotesSha256': candidate.sha256(notes), 'sourceCommit': args.source_sha, 'verificationRun': run['id'],
                             'verificationAttempt': run['run_attempt'], 'candidateVersion': staging, 'registryDigest': digest,
                             'assets': {p.name: candidate.sha256(p) for p in payload.iterdir()},
                             'installationSha256': candidate.sha256(work / 'installation.json')})
        journal(log, 'staged-installation-passed', {'digest': digest, 'assets': manifest['assets']})
        return
    assert args.stage_run, 'Publish requires an exact successful staging run'
    stage_run = api(f'repos/{REPO}/actions/runs/{args.stage_run}')
    assert stage_run['repository']['full_name'] == REPO and stage_run['head_repository']['full_name'] == REPO
    assert stage_run['path'] == '.github/workflows/release.yml' and stage_run['event'] == 'workflow_dispatch'
    assert stage_run['name'] == 'release' and stage_run['head_branch'] == 'main', 'Untrusted staging run'
    assert stage_run['head_sha'] == args.source_sha and stage_run['status'] == 'completed' and stage_run['conclusion'] == 'success'
    staged = work / 'staged'
    download(args.stage_run, f'release-stage-{args.stage_run}-{stage_run["run_attempt"]}', staged)
    stage = json.loads((staged / 'stage.json').read_text())
    payload = staged / 'assets'
    validate_stage(staged, stage, record, run)
    digest = stage['registryDigest']
    existing_version_digest = manifest_digest(args.version)
    matching_version(existing_version_digest, digest)
    assert manifest_digest(digest) == digest
    assert manifest_digest(digest, anonymous=True) == digest, 'Package must be public before version publication'
    package = api('orgs/busystack/packages/container/caldav-server')
    assert package['visibility'] == 'public' and package['repository']['full_name'] == REPO
    # GITHUB_TOKEN cannot request repository Administration permission. The admin
    # dispatcher must check the documented setting API immediately before dispatch.
    assert args.immutability_confirmed, 'Admin must verify immutable releases before dispatch'
    journal(log, 'immutable-setting-admin-confirmation', {'confirmed': True})
    tag, release = check_release(args.source_sha, args.version)
    if release:
        assert (release.get('body') or '').strip() == (staged / 'release-notes.md').read_text().strip(), 'Conflicting existing release notes'
        expected_assets = stage['assets']
        assert set(asset['name'] for asset in release['assets']) <= expected_assets.keys(), 'Unexpected existing release asset'
        assert all(asset.get('digest') == 'sha256:' + expected_assets[asset['name']] for asset in release['assets']), 'Conflicting existing release assets'
    if not tag:
        api(f'repos/{REPO}/git/refs', method='POST', fields={'ref': 'refs/tags/' + versions.tag(args.version), 'sha': args.source_sha})
    journal(log, 'exact-tag-created-or-matched', {'sha': args.source_sha})
    if existing_version_digest is None:
        promote_manifest(digest, args.version)
    assert manifest_digest(args.version) == digest
    journal(log, 'version-image-created-or-matched', {'digest': digest})
    if not release:
        notes = staged / 'release-notes.md'
        # The releases listing can lag after draft creation (and the by-tag endpoint
        # deliberately excludes drafts).  Preserve the create response instead of
        # treating that transient visibility gap as a failed publication.
        release = create_draft_release(versions.tag(args.version), args.source_sha, args.version, notes.read_text())
    journal(log, 'release-created-or-matched', {'releaseId': release['id'], 'draft': release['draft'], 'tag': release['tag_name']})
    expected = stage['assets']
    existing = {asset['name']: asset for asset in release['assets']}
    assert set(existing) <= set(expected), 'Unexpected release asset'
    for name, asset in existing.items():
        assert asset.get('digest') == 'sha256:' + expected[name], 'Conflicting release asset: ' + name
    if release['draft']:
        for name in sorted(set(expected) - set(existing)):
            subprocess.run(['gh', 'release', 'upload', versions.tag(args.version), str(payload / name), '--repo', REPO], check=True)
    remote = api(f'repos/{REPO}/releases/{release["id"]}')
    assert remote['tag_name'] == versions.tag(args.version), 'Release tag changed during publication'
    assert {asset['name']: asset.get('digest') for asset in remote['assets']} == {name: 'sha256:' + sha for name, sha in expected.items()}
    journal(log, 'draft-assets-verified', {'assets': expected})
    if remote['draft']:
        subprocess.run(['gh', 'release', 'edit', versions.tag(args.version), '--repo', REPO, '--draft=false', '--latest'], check=True)
    published = api(f'repos/{REPO}/releases/{release["id"]}')
    assert published['tag_name'] == versions.tag(args.version) and published['immutable'] and not published['draft']
    journal(log, 'immutable-release-published', {'url': published['html_url'], 'digest': digest})
    attestation = verify_release_attestation(versions.tag(args.version))
    candidate.write_json(work / 'release-attestation.json', attestation)
    for asset in sorted(payload.iterdir()):
        subprocess.run(['gh', 'release', 'verify-asset', versions.tag(args.version), str(asset), '--repo', REPO], check=True)
    journal(log, 'release-attestation-and-assets-verified', {'assets': sorted(expected)})
    subprocess.run(['python3', str(ROOT / 'scripts/verify-installation-bundle.py'), '--public', '--version', args.version, '--output', str(work / 'anonymous-installation.json')], check=True)
    journal(log, 'anonymous-installation-passed', {'sha': args.source_sha, 'digest': digest})


if __name__ == '__main__':
    main()
