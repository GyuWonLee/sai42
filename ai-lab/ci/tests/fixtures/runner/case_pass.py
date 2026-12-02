import unittest


class Pass(unittest.TestCase):
    def test_a(self):
        self.assertEqual(1 + 1, 2)

    def test_b(self):
        self.assertTrue("ok")

    @unittest.skip("optional sample missing")
    def test_optional(self):
        pass
