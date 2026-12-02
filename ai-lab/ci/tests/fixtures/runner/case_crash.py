import os
import unittest


class Crash(unittest.TestCase):
    def test_kills_process(self):
        os._exit(7)  # the child dies before writing results
