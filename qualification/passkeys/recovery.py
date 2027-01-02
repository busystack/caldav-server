"""Real HTTPS recovery checkpoint; state and credentials stay in the private fixture directory."""

import hashlib
from html.parser import HTMLParser
import json
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as XML
from uuid import uuid4
import tls
import workload_measurement
import audit_corpus
import packaged_clients


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class Checkpoint:
    def __init__(self, root, directory, operations, base, oidc, issuer, environments):
        self.root, self.directory, self.operations, self.base = root, directory, operations, base
        self.oidc, self.issuer, self.environments = oidc, issuer, environments
        self.ca = directory / 'ca.pem'
        self.exchange = directory / 'recovery.json'
        self.attachments = []
        self.workload = None
        self.clients = None
        self.audit_corpus = audit_corpus.Corpus(self)
        self.content = ('BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//BusyStack independent recovery fixture//EN\r\n'
            'BEGIN:VTODO\r\nUID:https-recovery-fixture\r\nDTSTAMP:20261027T000000Z\r\n'
            'SUMMARY:Restored task ✓\r\nSTATUS:IN-PROCESS\r\nPRIORITY:5\r\nPERCENT-COMPLETE:25\r\n'
            'X-RESTORE-PRESERVED;X-ORIGIN=independent:opaque client data\r\nEND:VTODO\r\nEND:VCALENDAR\r\n').encode()

    def request(self, path, method='GET', headers=None, body=None):
        # Space correctness probes below the proxy budget, including on fast CI runners.
        # A 429 still fails the original assertion. The capacity workload runs independently.
        time.sleep(0.04)
        request = urllib.request.Request(self.base + path, method=method, headers=headers or {}, data=body)
        try:
            response = tls.opener(self.ca, NoRedirect).open(request, timeout=20)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            data = response.read(1048577)
            assert len(data) <= 1048576, 'Recovery response exceeded its limit'
            return response.status, response.headers, data

    def report(self, encoded, token=None, path=None, limit=None):
        request = XML.Element('{DAV:}sync-collection')
        XML.SubElement(request, '{DAV:}sync-token').text = token
        XML.SubElement(request, '{DAV:}sync-level').text = '1'
        if limit is not None:
            XML.SubElement(XML.SubElement(request, '{DAV:}limit'), '{DAV:}nresults').text = str(limit)
        XML.SubElement(XML.SubElement(request, '{DAV:}prop'), '{DAV:}getetag')
        return self.request(path or self.collection_path, 'REPORT',
            {'Authorization': 'Basic ' + encoded, 'Content-Type': 'application/xml', 'Depth': '0'}, XML.tostring(request))

    def backup(self, environment):
        self.saved = json.loads(self.exchange.read_text())
        username = self.saved['username'].replace("'", "''")
        self.owner = self.operations.sql(environment, "SELECT id FROM accounts WHERE username='" + username + "';")
        self.collection_path = '/dav/calendars/' + self.owner + '/' + self.saved['collection'] + '/'
        self.resource_path = self.collection_path + 'restoration-fixture.ics'
        basic = {'Authorization': 'Basic ' + self.saved['encoded']}
        status, _, _ = self.request(self.resource_path, 'PUT',
            {**basic, 'Content-Type': 'text/calendar;charset=utf-8', 'If-None-Match': '*'}, self.content)
        assert status == 201, 'Recovery VTODO creation failed'
        status, _, data = self.request(self.resource_path, headers=basic)
        assert status == 200 and data == self.content
        self.store_language(self.saved['encoded'])
        status, _, data = self.report(self.saved['encoded'])
        assert status == 207
        document = XML.fromstring(data)
        self.token = document.findtext('{DAV:}sync-token')
        assert self.token and any(value.text and value.text.endswith('/restoration-fixture.ics') for value in document.findall('.//{DAV:}href'))
        assert self.request(self.resource_path, headers={'Authorization': 'Bearer ' + self.saved['grant']['accessToken']})[0] == 200
        self.reader = self.operations.sql(environment, "SELECT id FROM accounts WHERE username='" + self.saved['readerUsername'] + "';")
        self.writer = self.operations.sql(environment, "SELECT id FROM accounts WHERE username='" + self.saved['writerUsername'] + "';")
        self.reader_path = '/dav/calendars/' + self.reader + '/' + self.saved['collection'] + '/restoration-fixture.ics'
        self.permissions(environment)
        self.seed_journal(environment)
        self.audit_corpus.seed(environment)
        self.epoch = self.operations.sql(environment, 'SELECT recovery_epoch FROM system_state WHERE id=1;')
        if self.clients is not None:
            packaged_clients.verify(self, self.clients)
        if self.workload is not None:
            workload_measurement.observe(self, environment, self.workload['python'], self.workload['output'])
        # Use the supported public-client refresh flow after long measurements; never extend token policy.
        self.refresh_retained_grant()
        # The dump must contain a demonstrably live authenticated session, not an expired cookie.
        self.verify_snapshot_session()
        print('HTTPS_RECOVERY_LIVE_SNAPSHOT_SESSION_VERIFIED',flush=True)
        # Benchmarking must not turn the revoked-credential proof into an accidental expiry test.
        assert self.request(self.resource_path, headers=basic)[0] == 200, 'Snapshot DAV credential expired before backup'
        assert self.request(self.resource_path, headers={'Authorization': 'Bearer ' + self.saved['grant']['accessToken']})[0] == 200, 'Snapshot access token expired before backup; issue a fresh grant before qualification'
        self.archive = self.directory / 'https-recovery.dump'
        self.operations.execute(['./scripts/backup.sh', str(self.archive)], environment)
        print('HTTPS_RECOVERY_SNAPSHOT_WITH_VALID_DAV_OAUTH_AND_SYNC_CREATED', flush=True)

    def seed_journal(self, environment):
        basic = {'Authorization': 'Basic ' + self.saved['encoded']}

        def discover(path, namespace, property_name):
            document = XML.Element('{DAV:}propfind')
            XML.SubElement(XML.SubElement(document, '{DAV:}prop'), namespace + property_name)
            status, _, payload = self.request(path, 'PROPFIND',
                {**basic, 'Depth': '0', 'Content-Type': 'application/xml'}, XML.tostring(document))
            assert status == 207
            href = XML.fromstring(payload).findtext(f'.//{namespace}{property_name}/{{DAV:}}href')
            assert href
            candidate = urllib.parse.urlsplit(urllib.parse.urljoin(self.base + path, href))
            origin = urllib.parse.urlsplit(self.base)
            prefix = origin.path.rstrip('/')
            assert (candidate.scheme, candidate.netloc) == (origin.scheme, origin.netloc)
            assert candidate.path.startswith(prefix + '/dav/')
            return candidate.path[len(prefix):]

        principal = discover('/dav/', '{DAV:}', 'current-user-principal')
        home = discover(principal, '{urn:ietf:params:xml:ns:caldav}', 'calendar-home-set')
        self.journal_path = home.rstrip('/') + '/restoration-journals/'
        self.journal_member = self.journal_path + 'kept-journal.ics'
        deleted = self.journal_path + 'deleted-journal.ics'
        create = (b'<C:mkcalendar xmlns:C="urn:ietf:params:xml:ns:caldav" xmlns:D="DAV:">'
            b'<D:set><D:prop><D:displayname>Restoration journals</D:displayname>'
            b'<C:supported-calendar-component-set><C:comp name="VJOURNAL"/>'
            b'</C:supported-calendar-component-set></D:prop></D:set></C:mkcalendar>')
        assert self.request(self.journal_path, 'MKCALENDAR',
            {**basic, 'Content-Type': 'application/xml'}, create)[0] == 201
        raw = (b'BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//BusyStack//Recovery journal//EN\r\n'
            b'BEGIN:VJOURNAL\r\nUID:recovery-journal\r\nDTSTAMP:20261126T000000Z\r\n'
            b'DESCRIPTION;LANGUAGE=en:Original\r\nDESCRIPTION;LANGUAGE=fr:Second\r\n'
            b'X-RESTORE:Preserved\r\nEND:VJOURNAL\r\nEND:VCALENDAR\r\n')
        put = {**basic, 'Content-Type': 'text/calendar; charset=utf-8'}
        status, headers, _ = self.request(self.journal_member, 'PUT', {**put, 'If-None-Match': '*'}, raw)
        assert status == 201
        self.journal_content = raw.replace(b'Original', b'Updated before backup')
        status, changed, _ = self.request(self.journal_member, 'PUT', {**put, 'If-Match': headers['ETag']},
            self.journal_content)
        assert status == 204 and changed['ETag'] != headers['ETag']
        self.journal_etag = changed['ETag']
        status, tombstone, _ = self.request(deleted, 'PUT', {**put, 'If-None-Match': '*'},
            raw.replace(b'UID:recovery-journal', b'UID:recovery-journal-deleted'))
        assert status == 201
        assert self.request(deleted, 'DELETE', {**basic, 'If-Match': tombstone['ETag']})[0] == 204
        principal_base = self.base + '/dav/principals/'
        ace = ''.join(f'<D:ace><D:principal><D:href>{principal_base}{account}/</D:href></D:principal>'
            f'<D:grant><D:privilege><D:read/></D:privilege>{write}</D:grant></D:ace>'
            for account, write in [(self.reader, ''), (self.writer, '<D:privilege><D:write/></D:privilege>')])
        assert self.request(self.journal_path, 'ACL', {**basic, 'Content-Type': 'application/xml'},
            f'<D:acl xmlns:D="DAV:">{ace}</D:acl>'.encode())[0] == 200
        status, _, inventory = self.report(self.saved['encoded'], path=self.journal_path)
        assert status == 207
        self.journal_token = XML.fromstring(inventory).findtext('{DAV:}sync-token')
        assert self.journal_token
        self.journal_collection = self.operations.sql(environment,
            "SELECT id FROM collections WHERE name='Restoration journals' AND component='VJOURNAL';")

    def verify_journal(self, current):
        owner = {'Authorization': 'Basic ' + current['recoveredEncoded']}
        assert self.request(self.journal_member, headers={'Authorization': 'Basic ' + self.saved['encoded']})[0] == 401
        status, headers, content = self.request(self.journal_member, headers=owner)
        assert status == 200 and headers['ETag'] == self.journal_etag and content == self.journal_content
        status, _, invalid = self.report(current['recoveredEncoded'], self.journal_token, path=self.journal_path)
        assert status == 403 and XML.fromstring(invalid).find('{DAV:}valid-sync-token') is not None
        status, _, rebuilt = self.report(current['recoveredEncoded'], path=self.journal_path)
        assert status == 207
        doc = XML.fromstring(rebuilt)
        assert doc.findtext('{DAV:}sync-token') not in ('', None, self.journal_token)
        members = [node.text.rsplit('/', 1)[-1] for node in doc.findall('.//{DAV:}href') if node.text]
        assert 'kept-journal.ics' in members and 'deleted-journal.ics' not in members
        assert self.request(self.journal_path + 'deleted-journal.ics', headers=owner)[0] == 404
        reader = {'Authorization': 'Basic ' + current['readerEncoded']}
        path = f'/dav/calendars/{self.reader}/{self.journal_collection}/kept-journal.ics'
        status, _, content = self.request(path, headers=reader)
        assert status == 200 and content == self.journal_content
        assert self.request(path, 'DELETE', {**reader, 'If-Match': self.journal_etag})[0] == 403
        print('HTTPS_RECOVERY_DAV_JOURNAL_UPDATE_SHARED_READBACK_FRESH_SYNC_AND_NO_RESURRECTION_PASSED', flush=True)

    def verify_snapshot_session(self):
        """Prove the current authenticated account page, independent of obsolete page copy."""
        class AccountPage(HTMLParser):
            def __init__(self):
                super().__init__()
                self.main = self.identity = self.logout = self.csrf = self.in_logout = False
                self.paragraph = None
            def handle_data(self, value):
                if self.paragraph is not None and value.strip():
                    self.paragraph.append(value.strip())
            def handle_starttag(self, tag, attributes):
                attributes = dict(attributes)
                if tag == 'main' and attributes.get('id') == 'main':
                    self.main = True
                if tag == 'p' and self.main:
                    self.paragraph = []
                if tag == 'form':
                    self.in_logout = (attributes.get('method', '').lower() == 'post'
                        and urllib.parse.urlsplit(attributes.get('action', '')).path == logout)
                    self.logout |= self.in_logout
                if tag == 'input' and self.in_logout:
                    self.csrf |= attributes.get('name') == '_csrf' and bool(attributes.get('value'))
            def handle_endtag(self, tag):
                if tag == 'p' and self.paragraph is not None:
                    self.identity |= (len(self.paragraph) >= 3
                        and self.paragraph[0] == 'Signed in as' and self.paragraph[-2] == username)
                    self.paragraph = None
                if tag == 'main': self.main = False
                if tag == 'form': self.in_logout = False
        logout = urllib.parse.urlsplit(self.base).path.rstrip('/') + '/logout'
        username = self.saved['username']
        status, _, body = self.request('/', headers={'Cookie':'__Host-CalDAV='+self.saved['snapshotCookie']})
        page = AccountPage()
        page.feed(body.decode('utf-8'))
        assert status == 200 and page.identity and page.logout and page.csrf, 'Snapshot browser session must identify its authenticated account and protected logout form at backup'

    def refresh_retained_grant(self):
        old=self.saved['grant']
        status,_,body=self.request('/oauth2/token','POST',{'Content-Type':'application/x-www-form-urlencoded'},
            urllib.parse.urlencode({'grant_type':'refresh_token','client_id':old['clientId'],
                'refresh_token':old['refreshToken']}).encode())
        assert status==200, 'Retained public grant must refresh through the real token endpoint'
        current=json.loads(body)
        assert current.get('token_type','').lower()=='bearer'
        assert type(current.get('expires_in')) is int and current['expires_in']>0
        for key,previous in [('access_token','accessToken'),('refresh_token','refreshToken')]:
            assert isinstance(current.get(key),str) and len(current[key])>40 and current[key]!=old[previous], 'Expected actual opaque credential rotation'
        if 'scope' in current: assert 'dav' in current['scope'].split()
        self.saved['grant']={**old,'accessToken':current['access_token'],'refreshToken':current['refresh_token'],
            'accessExpiresAt':int(time.time()*1000)+current['expires_in']*1000}
        self.exchange.write_text(json.dumps(self.saved))
        self.exchange.chmod(0o600)
        print('HTTPS_RECOVERY_RETAINED_GRANT_REFRESHED_BEFORE_BACKUP',flush=True)

    def restore(self, environment):
        source = environment.copy()
        self.operations.compose(source, 'stop', 'application', 'reverse-proxy')
        restored = source.copy()
        restored['COMPOSE_PROJECT_NAME'] += '-restored'
        self.environments.append(restored)
        self.operations.compose(restored, 'up', '-d', '--wait', '--wait-timeout', '120', 'database')
        if self.oidc is not None:
            # Keep the existing independent provider running; connect only our fixture container/network.
            upstream = self.operations.compose(source, 'ps', '--quiet', 'upstream')
            network = restored['COMPOSE_PROJECT_NAME'] + '_default'
            metadata = json.loads(self.operations.execute(['docker', 'inspect', upstream], source))[0]
            assert metadata['Config']['Labels']['com.docker.compose.project'] == source['COMPOSE_PROJECT_NAME']
            graph = json.loads(self.operations.execute(['docker', 'network', 'inspect', network], source))[0]
            assert graph['Labels']['com.docker.compose.project'] == restored['COMPOSE_PROJECT_NAME']
            self.operations.execute(['docker', 'network', 'connect', '--alias', 'idp.identity.test', network, upstream], source)
            self.attachments.append((network, upstream))
        self.operations.execute(['./scripts/restore.sh', str(self.archive)], restored)
        assert self.operations.sql(restored, 'SELECT count(*) FROM accounts WHERE enabled;') == '0'
        for table in ['dav_credentials', 'oauth2_authorization', 'oauth2_authorization_consent',
            'spring_session', 'user_credentials', 'account_recovery_codes', 'webauthn_ceremonies', 'sync_continuations']:
            assert self.operations.sql(restored, 'SELECT count(*) FROM ' + table + ';') == '0', table
        assert self.operations.sql(restored, 'SELECT recovery_epoch FROM system_state WHERE id=1;') != self.epoch
        assert self.operations.sql(restored, "SELECT encode(sha256(content),'hex') FROM calendar_resources WHERE name='restoration-fixture.ics';") == hashlib.sha256(self.content).hexdigest()
        assert self.operations.sql(restored, "SELECT owner_id FROM collections WHERE id='" + self.saved['collection'] + "';") == self.owner
        self.permissions(restored)
        self.audit_corpus.assert_database(restored)
        # The fixture identities/grants are known and reviewed; recover exactly the selected user.
        if self.oidc is None:
            self.operations.compose(restored, 'run', '--rm', '--no-deps', '--user', self.operator,
                '--volume', str(self.directory / 'restore-password') + ':/recovery-password:ro', 'application',
                '--spring.main.web-application-type=none', '--busystack.recover-account=true',
                '--busystack.recovery-username=' + self.saved['username'], '--busystack.recovery-password-file=/recovery-password')
        else:
            self.operations.compose(restored, 'run', '--rm', '--no-deps', 'application',
                '--spring.main.web-application-type=none', '--busystack.recover-external-account=true',
                '--busystack.recovery-username=' + self.saved['username'], '--busystack.recovery-issuer=' + self.issuer,
                '--busystack.recovery-subject=' + self.oidc.SUBJECT)
        self.operations.compose(restored, 'run', '--rm', '--no-deps', '--user', self.operator,
            '--volume', str(self.directory / 'reader-restore-password') + ':/recovery-password:ro', 'application',
            '--spring.main.web-application-type=none', '--busystack.recover-account=true',
            '--busystack.recovery-username=' + self.saved['readerUsername'], '--busystack.recovery-password-file=/recovery-password')
        assert self.operations.sql(restored, 'SELECT count(*) FROM accounts WHERE enabled;') == '2'
        assert self.operations.sql(restored, "SELECT enabled FROM accounts WHERE id='" + self.writer + "';") == 'f'
        self.operations.compose(restored, 'up', '-d', '--no-build', 'application')
        self.operations.compose(restored, 'up', '-d', '--no-build', '--wait', '--wait-timeout', '240', 'reverse-proxy')
        return restored

    def store_language(self, encoded):
        headers={'Authorization':'Basic '+encoded,'Content-Type':'application/xml'}
        body=('<D:propertyupdate xmlns:D="DAV:" xmlns:X="urn:busystack:recovery" xml:lang="en">'
            '<D:set><D:prop><X:root> before <X:b xml:lang="fr">bonjour</X:b> after </X:root></D:prop></D:set>'
            '<D:set xml:lang="fr"><D:prop><X:operation>operation</X:operation></D:prop></D:set>'
            '<D:set><D:prop xml:lang="de"><X:prop>prop</X:prop><X:empty xml:lang="">empty</X:empty></D:prop></D:set>'
            '</D:propertyupdate>').encode()
        status,_,response=self.request(self.resource_path,'PROPPATCH',headers,body)
        assert status==207 and b' 200 OK' in response
        self.verify_language(encoded)
        temporary=self.collection_path.rsplit('/',2)[0]+'/language-copy-'+uuid4().hex+'/'
        create=('<C:mkcalendar xmlns:C="urn:ietf:params:xml:ns:caldav" xmlns:D="DAV:" xmlns:X="urn:busystack:recovery" xml:lang="es"><D:set><D:prop>'
            '<C:supported-calendar-component-set><C:comp name="VTODO"/></C:supported-calendar-component-set><X:created>inherited</X:created>'
            '</D:prop></D:set></C:mkcalendar>').encode()
        assert self.request(temporary,'MKCALENDAR',headers,create)[0]==201
        try:
            copied=temporary+'copied.ics';moved=temporary+'moved.ics'
            assert self.request(self.resource_path,'COPY',{**headers,'Destination':self.base+copied})[0]==201
            self.verify_language(encoded,copied)
            assert self.request(copied,'MOVE',{**headers,'Destination':self.base+moved})[0]==201
            self.verify_language(encoded,moved)
            status,_,data=self.request(temporary,'PROPFIND',{**headers,'Depth':'0'},
                b'<D:propfind xmlns:D="DAV:" xmlns:X="urn:busystack:recovery"><D:prop><X:created/></D:prop></D:propfind>')
            assert status==207 and XML.fromstring(data).find('.//{urn:busystack:recovery}created').attrib['{http://www.w3.org/XML/1998/namespace}lang']=='es'
        finally:
            assert self.request(temporary,'DELETE',headers)[0]==204
        print('HTTPS_INHERITED_XML_LANGUAGE_MIXED_CONTENT_MKCALENDAR_PROPPATCH_COPY_MOVE_PASSED',flush=True)

    def verify_language(self, encoded, path=None):
        status,_,data=self.request(path or self.resource_path,'PROPFIND',
            {'Authorization':'Basic '+encoded,'Content-Type':'application/xml','Depth':'0'},
            b'<D:propfind xmlns:D="DAV:" xmlns:X="urn:busystack:recovery"><D:prop><X:root/><X:operation/><X:prop/><X:empty/></D:prop></D:propfind>')
        assert status==207
        doc=XML.fromstring(data);lang='{http://www.w3.org/XML/1998/namespace}lang';ns='{urn:busystack:recovery}'
        for name,value in [('root','en'),('operation','fr'),('prop','de'),('empty','')]:
            assert doc.find('.//'+ns+name).attrib[lang]==value
        prop=doc.find('.//'+ns+'root');assert prop.text==' before ' and prop[0].text=='bonjour' and prop[0].tail==' after ' and prop[0].attrib[lang]=='fr'

    def permissions(self, environment):
        for account, permission in [(self.reader, 'READ'), (self.writer, 'WRITE')]:
            assert self.operations.sql(environment, "SELECT permission FROM collection_members WHERE collection_id='"
                + self.saved['collection'] + "' AND account_id='" + account + "';") == permission

    @property
    def operator(self):
        import os
        return str(os.getuid()) + ':' + str(os.getgid())

    def verify(self):
        current = json.loads(self.exchange.read_text())
        status,_,_=self.request('/', headers={'Cookie':'__Host-CalDAV='+self.saved['snapshotCookie']})
        assert status in (302,303,401,403), 'The actual session valid at backup must not revive after restoration'
        assert self.request(self.resource_path, headers={'Authorization': 'Basic ' + self.saved['encoded']})[0] == 401
        assert time.time() * 1000 < self.saved['grant']['accessExpiresAt'], 'Restore access-token proof exceeded natural expiry; rerun with fresh credentials'
        assert self.request(self.resource_path, headers={'Authorization': 'Bearer ' + self.saved['grant']['accessToken']})[0] == 401
        status, _, data = self.request('/oauth2/token', 'POST', {'Content-Type': 'application/x-www-form-urlencoded'},
            urllib.parse.urlencode({'grant_type': 'refresh_token', 'client_id': self.saved['grant']['clientId'],
                'refresh_token': self.saved['grant']['refreshToken']}).encode())
        assert status == 400 and json.loads(data)['error'] == 'invalid_grant'
        status, _, data = self.request(self.resource_path, headers={'Authorization': 'Basic ' + current['recoveredEncoded']})
        assert status == 200 and data == self.content
        self.verify_language(current['recoveredEncoded'])
        status, _, data = self.report(current['recoveredEncoded'], self.token)
        assert status == 403 and XML.fromstring(data).find('{DAV:}valid-sync-token') is not None
        status, _, data = self.report(current['recoveredEncoded'])
        assert status == 207
        report = XML.fromstring(data)
        assert report.findtext('{DAV:}sync-token') and report.findtext('{DAV:}sync-token') != self.token
        assert any(value.text and value.text.endswith('/restoration-fixture.ics') for value in report.findall('.//{DAV:}href'))
        reader = {'Authorization': 'Basic ' + current['readerEncoded']}
        status, headers, data = self.request(self.reader_path, headers=reader)
        assert status == 200 and data == self.content, 'Restored READ share must serve the authoritative task'
        changed = self.content.replace(b'PERCENT-COMPLETE:25', b'PERCENT-COMPLETE:50')
        assert self.request(self.reader_path, 'PUT', {**reader, 'Content-Type': 'text/calendar',
            'If-Match': headers['ETag']}, changed)[0] == 403, 'Restored READ recipient must not write'
        assert self.request(self.resource_path, headers={'Authorization': 'Basic ' + current['recoveredEncoded']})[2] == self.content
        print('HTTPS_RECOVERY_RESTORED_READ_SHARE_GET_ALLOWED_PUT_DENIED', flush=True)
        print('HTTPS_RECOVERY_OLD_CREDENTIALS_AND_SYNC_REJECTED_FRESH_ACCESS_PRESERVES_TASK', flush=True)
        self.audit_corpus.verify_restored(current['recoveredEncoded'], current['readerEncoded'])
        self.verify_journal(current)

    def verify_revoked_reader(self):
        current = json.loads(self.exchange.read_text())
        assert self.request(self.reader_path, headers={'Authorization': 'Basic ' + current['readerEncoded']})[0] in (403, 404)
        status, _, content = self.request(self.resource_path, headers={'Authorization': 'Basic ' + current['recoveredEncoded']})
        assert status == 200 and content == self.content
        print('HTTPS_RECOVERY_REVOKED_READER_DENIED_OWNER_TASK_PRESERVED', flush=True)
        self.audit_corpus.revoke(current['recoveredEncoded'], current['readerEncoded'])

    def disconnect(self, environment):
        for network, upstream in reversed(self.attachments):
            self.operations.execute(['docker', 'network', 'disconnect', network, upstream], environment)
