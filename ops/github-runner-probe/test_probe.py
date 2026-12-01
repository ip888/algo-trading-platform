import contextlib
import io
import json
import os
import unittest
from unittest.mock import patch
import probe


class ProbeSafetyTest(unittest.TestCase):
    def test_missing_secret_still_checks_network_but_never_runs_exec(self):
        with patch.dict(os.environ, {}, clear=True), patch.object(probe, "http", return_value=(401, None)) as request:
            output = io.StringIO()
            with contextlib.redirect_stdout(output):
                self.assertEqual(2, probe.main())
            report = json.loads(output.getvalue())
            self.assertTrue(report["fly_network_reachable"])
            self.assertEqual("missing_repository_secret_FLY_API_TOKEN", report["blocker"])
            self.assertEqual(3, request.call_count)
            self.assertTrue(all(call.kwargs.get("payload") is None for call in request.call_args_list))

    def test_invalid_credential_and_financial_response_are_not_printed(self):
        secret = "sensitive-example-not-a-real-token"
        with patch.dict(os.environ, {"FLY_API_TOKEN": secret}, clear=True), patch.object(probe, "http", return_value=(403, {"equity": "PRIVATE"})):
            output = io.StringIO()
            with contextlib.redirect_stdout(output):
                self.assertEqual(3, probe.main())
            self.assertNotIn(secret, output.getvalue())
            self.assertNotIn("PRIVATE", output.getvalue())

    def test_rejects_secret_transmission_to_other_hosts_and_mutation_routes(self):
        with self.assertRaises(ValueError):
            probe.http("https://example.com", "secret")
        with self.assertRaises(ValueError):
            probe.http(probe.MACHINES, "secret", {"action": "start"})
        with self.assertRaises(ValueError):
            probe.http(probe.MACHINES + "/machine/start", "secret", {})

    def test_redirects_are_not_followed(self):
        handler = probe.NoRedirect()
        request = probe.urllib.request.Request(probe.MACHINES)
        with self.assertRaises(probe.urllib.error.HTTPError):
            handler.redirect_request(request, None, 302, "redirect", {}, "https://other.example")


if __name__ == "__main__":
    unittest.main()
