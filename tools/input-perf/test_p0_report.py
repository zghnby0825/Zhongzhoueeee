#!/usr/bin/env python3
"""unittest-discovery wrapper for test-p0-report.py."""
import importlib.util
from pathlib import Path


SCRIPT = Path(__file__).with_name("test-p0-report.py")
SPEC = importlib.util.spec_from_file_location("test_p0_report_hyphenated", SCRIPT)
MODULE = importlib.util.module_from_spec(SPEC)
assert SPEC.loader is not None
SPEC.loader.exec_module(MODULE)

P0ReportSchemaTest = MODULE.P0ReportSchemaTest
P0ArtifactExtractionTest = MODULE.P0ArtifactExtractionTest


if __name__ == "__main__":
    import unittest
    unittest.main()
