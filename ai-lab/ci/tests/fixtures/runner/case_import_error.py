import unittest

import definitely_missing_module_for_ai_ci  # noqa: F401  (a required package that is not installed)


class NeverLoaded(unittest.TestCase):
    def test_x(self):
        pass
