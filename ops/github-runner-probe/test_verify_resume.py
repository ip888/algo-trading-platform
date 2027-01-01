import unittest
from unittest.mock import patch
import verify_resume as verify


class ResumeTest(unittest.TestCase):
    def setUp(self):
        self.evaluation=dict(status="ready", timestamp="2026-12-21T19:47:36Z",lastCompleted="2026-12-21T19:47:32Z")
        self.now = verify.datetime.fromisoformat("2026-12-21T19:47:37+00:00").timestamp()

    def test_fresh_proof_required(self):
        for key,val in (("status","unavailable"),("timestamp","2026-12-21T19:45:57Z"),
                        ("lastCompleted","2026-12-21T19:45:57Z")):
            self.assertFalse(verify.observed({**self.evaluation,key:val},self.now-95,self.now))
        self.assertFalse(verify.observed(self.evaluation,self.now-1,self.now))

    def test_long_first_scan_and_timeout(self):
        for eventually in (True,False):
            t = [0]
            def read(path):
                self.assertEqual("health/evaluation",path)
                return self.evaluation if eventually and t[0]>=90 else {"status":"unavailable"}
            with patch.object(verify, "get", side_effect=read), \
                 patch.object(verify.time,"time",return_value=self.now), \
                 patch.object(verify.time,"monotonic",side_effect=lambda:t[0]), \
                 patch.object(verify.time,"sleep",side_effect=lambda s:t.__setitem__(0,t[0]+s)):
                self.assertEqual(eventually,verify.wait_for_evaluation(self.now-95))
                self.assertEqual(90 if eventually else 180,t[0])
