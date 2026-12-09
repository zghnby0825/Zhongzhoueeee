# SPDX-License-Identifier: LGPL-2.1-or-later
"""Asset verifier tests with ZIP fixtures, not an APK build or Android test."""
import importlib.util
import io
import json
from pathlib import Path
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location('apk_verify', ROOT / 'tools/verify-direct-rime-apk.py')
verify = importlib.util.module_from_spec(spec)
spec.loader.exec_module(verify)


class PackagedStrokeAssetsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.manifest = json.loads((ROOT / 'tools/stroke-data/manifest.json').read_text(encoding='utf-8'))
        cls.payload = {
            'assets/usr/share/rime-data/stroke-filter.tsv': (ROOT / 'native/rime-data/stroke-filter.tsv').read_bytes(),
            'assets/bundled/stroke-licenses/manifest.json': (ROOT / 'tools/stroke-data/manifest.json').read_bytes(),
            'assets/bundled/stroke-licenses/NOTICE.md': (ROOT / 'tools/stroke-data/NOTICE.md').read_bytes(),
            'assets/bundled/stroke-licenses/COPYING.project': (ROOT / 'LICENSE').read_bytes(),
        }
        for name in ('LICENSE.rime-stroke', 'COPYING.GPL-3.0', 'stroke-order.tsv'):
            cls.payload['assets/bundled/stroke-licenses/' + name] = (ROOT / 'tools/stroke-data/sources' / name).read_bytes()

    def check_fixture(self, payload=None, descriptor=None):
        stream = io.BytesIO()
        with zipfile.ZipFile(stream, 'w') as archive:
            for name, data in (self.payload if payload is None else payload).items():
                archive.writestr(name, data)
        stream.seek(0)
        with zipfile.ZipFile(stream) as archive:
            return verify.verify_stroke_data(archive, descriptor if descriptor is not None else {
                'files': {'usr/share/rime-data/stroke-filter.tsv': self.manifest['sha256']},
            })

    def test_valid_assets_and_notices(self):
        result = self.check_fixture()
        self.assertEqual(self.manifest['sha256'], result['sha256'])
        self.assertEqual(110125, result['characters'])

    def test_changed_table_is_rejected(self):
        payload = dict(self.payload)
        payload['assets/usr/share/rime-data/stroke-filter.tsv'] += '一\ts\n'.encode()
        with self.assertRaisesRegex(AssertionError, 'checksum'):
            self.check_fixture(payload)

    def test_missing_or_changed_license_is_rejected(self):
        for value in (None, b'truncated license'):
            payload = dict(self.payload)
            path = 'assets/bundled/stroke-licenses/LICENSE.rime-stroke'
            if value is None:
                del payload[path]
            else:
                payload[path] = value
            with self.subTest(value=value), self.assertRaises((KeyError, AssertionError)):
                self.check_fixture(payload)

    def test_missing_descriptor_entry_is_rejected(self):
        with self.assertRaisesRegex(AssertionError, 'not synchronized'):
            self.check_fixture(descriptor={'files': {}})

    def test_empty_or_wrong_descriptor_hash_is_rejected(self):
        for digest in ('', '0' * 64):
            with self.subTest(digest=digest), self.assertRaisesRegex(AssertionError, 'descriptor checksum'):
                self.check_fixture(descriptor={'files': {
                    'usr/share/rime-data/stroke-filter.tsv': digest,
                }})

    def test_host_notices_must_not_enter_rime_data(self):
        with self.assertRaisesRegex(AssertionError, 'Host stroke notices'):
            self.check_fixture(descriptor={'files': {
                'usr/share/rime-data/stroke-filter.tsv': self.manifest['sha256'],
                'bundled/stroke-licenses/NOTICE.md': 'fixture-placeholder',
            }})

    def test_wrong_packaged_provenance_is_rejected(self):
        payload = dict(self.payload)
        payload['assets/bundled/stroke-licenses/manifest.json'] = b'{}'
        with self.assertRaisesRegex(AssertionError, 'manifest mismatch'):
            self.check_fixture(payload)


if __name__ == '__main__':
    unittest.main()
