import unittest
from unittest.mock import patch
import verify_resume as verify


class ResumeTest(unittest.TestCase):
    def setUp(self):
        self.health = dict(status="healthy", releaseEntryState="EVALUATING", timestamp="2026-12-21T19:47:36Z")
        self.session = dict(status="OBSERVED", partial=False, lastOutcome="SCANNED",
                            evaluated=15, lastCompleted="2026-12-21T19:47:32Z")
        self.pause = dict(maintenance=False, paused=False)
        self.now = verify.datetime.fromisoformat("2026-12-21T19:47:37+00:00").timestamp()

    def test_progress_and_no_stale_or_paused_acceptance(self):
        def accepted():
            return verify.observed(self.health,self.session,self.pause,self.now-95,self.now)
        self.assertTrue(accepted())
        for obj,field,value in ((self.health,"releaseEntryState","OPEN_READY"),
                (self.session,"partial",True),(self.session,"evaluated",True),
                (self.session,"lastOutcome","BREAKER_TRIPPED"),
                (self.session,"lastCompleted","2026-12-21T19:45:57Z"),
                (self.pause,"maintenance",True),(self.pause,"paused",None)):
            with patch.dict(obj,{field:value}):
                self.assertFalse(accepted())
        self.assertFalse(verify.observed(self.health,self.session,self.pause,self.now-1,self.now))

    def test_long_first_scan_and_timeout(self):
        for eventually in (True,False):
            t = [0]
            def read(path):
                if not eventually or t[0]<90:
                    return {"releaseEntryState":"OPEN_READY"}
                return {"health":self.health, "diagnostics/session":self.session,
                        "trading/paused":self.pause}[path]
            with patch.object(verify, "get", side_effect=read), \
                 patch.object(verify.time,"time",return_value=self.now), \
                 patch.object(verify.time,"monotonic",side_effect=lambda:t[0]), \
                 patch.object(verify.time,"sleep",side_effect=lambda s:t.__setitem__(0,t[0]+s)):
                self.assertEqual(eventually,verify.wait_for_evaluation(self.now-95))
                self.assertEqual(90 if eventually else 180,t[0])
