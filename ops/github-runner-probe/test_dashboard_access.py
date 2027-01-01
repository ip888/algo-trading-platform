import io
import unittest
from unittest.mock import Mock
from market_observation import Reader, TRADING, DATA


class CredentialIsolation(unittest.TestCase):
    def test_credentials_stay_on_their_origins(self):
        reader=Reader({'APCA-API-KEY-ID':'broker'},dashboard_token='dashboard')
        reader.opener=Mock()
        reader.opener.open.side_effect=lambda *a,**kw:io.BytesIO(b'{}')
        for url in [TRADING+'/v2/clock',DATA+'/v2/stocks/quotes','http://127.0.0.1:8080/api/heartbeat']:
            reader(url)
            request=reader.opener.open.call_args.args[0]
            self.assertEqual('GET',request.get_method())
            if url.startswith('http:'):
                self.assertEqual({'Authorization':'Bearer dashboard'},request.headers)
            else:
                self.assertEqual(['broker'],list(request.headers.values()))
        with self.assertRaises(ValueError):
            reader('http://127.0.0.1:8080/api/account')
        self.assertEqual(3,reader.opener.open.call_count)
