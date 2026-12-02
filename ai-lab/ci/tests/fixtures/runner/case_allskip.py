import unittest


@unittest.skip("everything skipped")
class AllSkip(unittest.TestCase):
    def test_one(self):
        pass

    def test_two(self):
        pass
