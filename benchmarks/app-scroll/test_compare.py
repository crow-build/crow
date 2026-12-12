import unittest

from compare import compare, within_budget


def sample(version, run, total):
    return dict(screen="stack-push", device="phone", build="debug", version=version,
                block=1 if version == "before" else 2, run=run,
                columns=["FrameCompleted", "IntendedVsync"], frames=[[total + 1, 1]] * 40)


class CompareTest(unittest.TestCase):
    def setUp(self):
        self.rows = [sample(version, run, 10_000_000)
                     for version in ("before", "after") for run in range(1, 5)]

    def test_fractional_budget(self):
        for hz in (60, 90, 120):
            limit = 10**9 // hz
            self.assertEqual(0.5, within_budget([limit, limit + 1], hz))

    def test_tail_regression_and_boundary(self):
        self.rows[-1] = sample("after", 4, 11_000_000)
        self.assertFalse(compare(self.rows, 10)[0])
        self.rows[-1] = sample("after", 4, 12_000_000)
        failed, lines = compare(self.rows, 10)
        self.assertTrue(failed)
        self.assertIn("p95", lines[0])

    def test_reject_incomplete_duplicate_or_mixed_data(self):
        for rows in (self.rows[:-1], self.rows + self.rows[:1],
                     self.rows[:-1] + [dict(self.rows[-1], device="other")],
                     self.rows[:-1] + [dict(self.rows[-1], build="release")],
                     self.rows[:-1] + [dict(self.rows[-1], frames=[])]):
            with self.assertRaises(ValueError):
                compare(rows, 10)
