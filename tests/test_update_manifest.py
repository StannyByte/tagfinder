"""No real APK or signer used: fixture metadata and fictional bytes only."""
import hashlib
import pathlib
import sys
import tempfile
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1] / "scripts"))
from create_update_manifest import make_manifest


class ManifestTest(unittest.TestCase):
    def test_manifest_matches_exact_signed_artifact_metadata(self):
        with tempfile.TemporaryDirectory() as work:
            apk = pathlib.Path(work) / "TagFinder-1.2.3.apk"
            apk.write_bytes(b"fictional synthetic payload")
            result = make_manifest(apk, "package: name='dev.stannybyte.tiledogs' versionCode='11' versionName='1.2.3'")
            self.assertEqual(result["schemaVersion"], 1)
            self.assertEqual(result["versionCode"], 11)
            self.assertEqual(result["apkName"], apk.name)
            self.assertEqual(result["sha256"], hashlib.sha256(apk.read_bytes()).hexdigest())
            self.assertEqual(result["size"], len(apk.read_bytes()))
            with self.assertRaises(ValueError):
                make_manifest(apk, "package: name='dev.stannybyte.tiledogs.debug' versionCode='11' versionName='1.2.3'")
            with self.assertRaises(ValueError):
                make_manifest(apk, "package: name='dev.stannybyte.tiledogs' versionCode='0' versionName='1.2.3'")

    def test_bad_asset_name_rejected(self):
        with tempfile.TemporaryDirectory() as work:
            apk = pathlib.Path(work) / "unrelated.apk"
            apk.write_bytes(b"fictional")
            with self.assertRaises(ValueError):
                make_manifest(apk, "package: name='dev.stannybyte.tiledogs' versionCode='11' versionName='1.2.3'")


if __name__ == "__main__":
    unittest.main()
