import copy
from datetime import datetime, timedelta, timezone
from email.utils import format_datetime
import importlib.util
from pathlib import Path
import unittest


def module(file):
    path = Path(__file__).resolve().parents[2] / 'scripts' / file
    spec = importlib.util.spec_from_file_location(path.stem, path)
    value = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(value)
    return value


feed = module('ubuntu_feed.py')
gate = module('check-container-advisories.py')


class UbuntuFeedTest(unittest.TestCase):
    def setUp(self):
        self.entry = {
            'id': 'UBUNTU-CVE-2024-1234', 'severity': [{'type': 'Ubuntu', 'score': 'high'}],
            'affected': [{'package': {'name': 'example', 'ecosystem': 'Ubuntu:26.04:LTS'},
                          'ranges': [{'type': 'ECOSYSTEM', 'events': [{'introduced': '0'}]}]}]
        }

    def test_use_vendor_publication_time_independently_of_builder(self):
        now = datetime.now(timezone.utc).replace(microsecond=0)
        for age in (timedelta(hours=48), timedelta(hours=-2)):
            self.assertEqual(feed.fresh(format_datetime(now-age), now), now-age)
        for age in (timedelta(hours=48, seconds=1), timedelta(hours=-2, seconds=-1)):
            with self.assertRaises(ValueError):
                feed.fresh(format_datetime(now-age), now)

    def test_unknown_or_incomplete_data_fails_without_substituting_a_clean_report(self):
        for events in ([], [{'introduced': '1'}], [{'introduced':'0'}, {'limit':'2'}]):
            entry = copy.deepcopy(self.entry)
            entry['affected'][0]['ranges'][0]['events'] = events
            with self.assertRaises(ValueError):
                feed.patches(entry)
        del self.entry['severity']
        with self.assertRaises(ValueError):
            feed.patches(self.entry)

    def test_unfixed_and_fixed_with_epoch_and_distro_revision(self):
        value = feed.patches(self.entry)
        self.assertEqual(value['Priority'], 'high')
        self.assertEqual(value['Candidate'], 'CVE-2024-1234')
        self.assertEqual(value['Patches'], {'example': {'resolute': {'Status':'needed', 'Note':''}}})
        self.entry['affected'][0]['ranges'][0]['events'].append({'fixed':'1:2.0-1ubuntu2.4'})
        self.assertEqual(feed.patches(self.entry)['Patches'],
                         {'example': {'resolute': {'Status':'released', 'Note':'1:2.0-1ubuntu2.4'}}})
        self.entry['affected'][0]['package']['ecosystem'] = 'Ubuntu:26.04'
        self.assertIsNotNone(feed.patches(self.entry))
        self.entry['affected'][0]['package']['ecosystem'] = 'Ubuntu:24.04:LTS'
        self.assertIsNone(feed.patches(self.entry))

    def test_old_finding_cannot_be_silently_dropped_and_new_blocker_fails(self):
        issue = dict(VulnerabilityID='CVE-2024-1234', PkgName='example', InstalledVersion='1', Severity='MEDIUM')
        result = dict(Class='os-pkgs', Packages=[{'Name':'example'}], Vulnerabilities=[issue])
        doc = {'Metadata': {'OS': {'Family':'ubuntu', 'Name':'26.04'}}, 'Results':[result]}
        upstream = gate.inspect_packages(doc, {})
        result['Packages'] = [{'Name':'other'}]
        with self.assertRaises(ValueError):
            gate.verify_vendor_scan(upstream, doc, {})
        result['Packages'] = [{'Name':'example'}]
        result['Vulnerabilities'] = []
        with self.assertRaises(ValueError):
            gate.verify_vendor_scan(upstream, doc, {})
        result['Vulnerabilities'] = [dict(issue, Severity='HIGH')]
        gate.verify_vendor_scan(upstream, doc, {})
        now = datetime.now(timezone.utc)
        self.assertEqual(gate.analyze(doc, {'UpdatedAt':now.isoformat()}, now)['blockingFindings'], 1)
