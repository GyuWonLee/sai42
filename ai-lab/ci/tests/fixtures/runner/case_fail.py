import unittest


class Fail(unittest.TestCase):
    def test_good(self):
        pass

    def test_bad(self):
        self.assertEqual("expected", "actual")
