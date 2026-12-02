import time
import unittest


class Slow(unittest.TestCase):
    def test_hangs(self):
        time.sleep(60)
