import unittest

raise unittest.SkipTest("fastapi not installed")  # the pattern a test module uses when its package is missing


class NeverLoaded(unittest.TestCase):
    def test_x(self):
        pass
