#!/usr/bin/env python3
"""unittest-discovery wrapper for test-run-p0-baseline.py."""
import importlib.util
from pathlib import Path


SCRIPT = Path(__file__).with_name("test-run-p0-baseline.py")
SPEC = importlib.util.spec_from_file_location("test_run_p0_baseline_hyphenated", SCRIPT)
MODULE = importlib.util.module_from_spec(SPEC)
assert SPEC.loader is not None
SPEC.loader.exec_module(MODULE)

RunP0BaselineTest = MODULE.RunP0BaselineTest


if __name__ == "__main__":
    import unittest
    unittest.main()
