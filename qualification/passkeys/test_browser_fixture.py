"""The pinned browser fixture must reject partial official-package indexes."""
from pathlib import Path
import unittest


class BrowserFixtureBuildTest(unittest.TestCase):
    def test_apt_update_is_bounded_and_fails_closed_before_exact_install(self):
        dockerfile = (Path(__file__).parent / 'Dockerfile').read_text()
        self.assertIn('Acquire::Retries=3', dockerfile)
        self.assertIn('Acquire::http::Timeout=30', dockerfile)
        self.assertIn('Acquire::https::Timeout=30', dockerfile)
        self.assertIn('update -qq --error-on=any', dockerfile)
        self.assertIn('libnss3-tools=2:3.98-1ubuntu0.3', dockerfile)

    def test_pinned_fixture_build_executes_navigation_retry_regressions(self):
        dockerfile = (Path(__file__).parent / 'Dockerfile').read_text()
        self.assertIn('node --test navigation.test.mjs', dockerfile)
