import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


class ObservationRoundTripTest(unittest.TestCase):
    def test_timestamped_inventory_with_synthetic_recipient(self):
        scripts = Path(__file__).resolve().parent
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            key = root / "key.pem"
            subprocess.run(["openssl", "genpkey", "-algorithm", "RSA", "-pkeyopt",
                            "rsa_keygen_bits:2048", "-out", str(key)], check=True,
                           stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
            key.chmod(0o600)
            subprocess.run(["openssl", "pkey", "-in", str(key), "-pubout", "-out",
                            str(root / "production-inventory.pub")], check=True)
            encrypt = root / "encrypt_inventory.cjs"
            shutil.copyfile(scripts / encrypt.name, encrypt)
            fixture = b'{"synthetic":true}'
            marker = subprocess.run(["node", encrypt], input=fixture, check=True,
                                    capture_output=True).stdout
            source = root / "private-input"
            source.write_bytes(b"2026-12-01T20:33:47.1954903Z " + marker)
            output = root / "private-output"
            args = ["node", scripts / "decrypt_observation.cjs", source, output]
            env = dict(os.environ, BOT_OBSERVATION_KEY_FILE=str(key))
            result = subprocess.run(args, env=env, check=True, capture_output=True)
            self.assertEqual(output.read_bytes(), fixture)
            self.assertEqual(output.stat().st_mode & 0o777, 0o600)
            self.assertNotIn(fixture, result.stdout + result.stderr)
            output.write_bytes(b"existing")
            self.assertNotEqual(subprocess.run(args, env=env, capture_output=True).returncode, 0)
            self.assertEqual(output.read_bytes(), b"existing")
