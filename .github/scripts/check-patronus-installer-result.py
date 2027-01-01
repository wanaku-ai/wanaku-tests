"""Require every scenario of one Patronus installation test class to pass."""

import sys
import xml.etree.ElementTree as ET
from pathlib import Path

EXPECTED_SCENARIOS = {
    "PatronusInstallerITCase": 1,
    "PatronusInstallProgressITCase": 4,
}


def main():
    test_class = sys.argv[2]
    expected = EXPECTED_SCENARIOS[test_class]
    reports = list(Path(sys.argv[1]).glob(f"TEST-*.{test_class}.xml"))
    if len(reports) != 1:
        print(f"::error::{test_class}: expected one report, found {len(reports)}")
        return 1

    cases = ET.parse(reports[0]).findall("testcase")
    if len(cases) != expected:
        print(f"::error::{test_class}: expected {expected} scenarios, found {len(cases)}")
        return 1
    failed = [
        case.get("name")
        for case in cases
        if any(case.find(outcome) is not None for outcome in ("skipped", "failure", "error"))
    ]
    if failed:
        print(f"::error::{test_class}: scenarios did not pass: {', '.join(failed)}")
        return 1
    print(f"{test_class}: {expected} scenarios passed")
    return 0


if __name__ == "__main__":
    sys.exit(main())
