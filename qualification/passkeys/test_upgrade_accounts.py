"""Negative controls for the real TLS replacement harness."""
import unittest
from unittest.mock import patch

import run


class UpgradeAccountsTest(unittest.TestCase):
    def test_binding_preserves_both_identities_across_a_local_verifier_change(self):
        local, external = "a" * 64, "b" * 64
        with patch.object(run.operations, "sql", side_effect=[local, external] * 2) as sql:
            old = run.upgrade_accounts({}, True, False)
            new = run.upgrade_accounts({}, True, True)
        self.assertEqual(old, new)
        self.assertEqual(old, {"local": local, "federated": external})
        queries = [args[0][1] for args in sql.call_args_list]
        self.assertIn("password_hash LIKE '$2%'", queries[0])
        self.assertIn("password_hash LIKE '{pbkdf2-sha256-600k}%'", queries[2])
        self.assertEqual(queries[1], queries[3])
        self.assertIn("NOT a.administrator AND a.password_hash IS NULL", queries[1])
        for query in queries:
            for field in ("a.security_epoch", "c.credential_id", "c.public_key", "e.issuer", "e.subject"):
                self.assertIn(field, query)

    def test_absent_ambiguous_or_malformed_identity_result_fails_closed(self):
        for result in ("", "t", "a" * 64 + "\n" + "b" * 64):
            with self.subTest(length=len(result)), patch.object(run.operations, "sql", return_value=result):
                with self.assertRaisesRegex(RuntimeError, "one local account"):
                    run.upgrade_accounts({}, False, False)
        with patch.object(run.operations, "sql", side_effect=["a" * 64, ""]):
            with self.assertRaisesRegex(RuntimeError, "one federated account"):
                run.upgrade_accounts({}, True, False)
