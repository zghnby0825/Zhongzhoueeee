# SPDX-License-Identifier: LGPL-2.1-or-later
import unittest
import generate as g


class StrokeDataTest(unittest.TestCase):
    def test_rime_variants_and_supplementary(self):
        value = g.parse_rime('---\nname: x\n...\n望\tnhz\n望\tpsh\n𠀀\th\n')
        self.assertEqual({'nhz', 'psh'}, value['望'])
        self.assertEqual({'h'}, value['𠀀'])

    def test_shape_groups(self):
        data = g.parse_mainland('一\tH T\n乙\tHZG HZWG\n中\tS SG P D N\n')
        self.assertEqual({'hh'}, data['一'])
        self.assertEqual({'zz'}, data['乙'])
        self.assertEqual({'sspnn'}, data['中'])

    def test_mainland_overrides_instead_of_union(self):
        fallback = {'甲': {'h', 's'}, '乙': {'z', 'n'}}
        mainland = {'甲': {'p'}}
        result = g.merge(fallback, mainland)
        self.assertEqual({'p'}, result['甲'])
        self.assertEqual({'z', 'n'}, result['乙'])
        self.assertEqual({'h', 's'}, fallback['甲'])

    def test_sort_deduplicate(self):
        self.assertEqual('一\th\n乙\th\n乙\tz\n'.encode(),
                         g.encode({'乙': {'z', 'h', 'z'}, '一': {'h'}}))

    def test_bad_rime_rows_rejected(self):
        for row in ('甲乙\th', '甲\tx', '甲\t', '甲 h', '\ud800\th'):
            with self.subTest(row=repr(row)), self.assertRaises(ValueError):
                g.parse_rime('...\n' + row)

    def test_bad_mainland_rejected(self):
        for text in ('甲\tUNKNOWN', '甲\tH\n甲\tS', '甲乙\tH'):
            with self.subTest(text=text), self.assertRaises(ValueError):
                g.parse_mainland(text)

    def test_full_pinned_dataset(self):
        data, meta = g.generate()
        self.assertGreater(meta['characters'], 100000)
        self.assertGreater(meta['supplementary_characters'], 50000)
        self.assertEqual(6940, meta['mainland_characters'])
        self.assertIn('中\tszhs\n'.encode(), data)
        self.assertIn('好\tzphzsh\n'.encode(), data)

    def test_reproducible_output(self):
        self.assertEqual(g.generate(), g.generate())


if __name__ == '__main__':
    unittest.main()
