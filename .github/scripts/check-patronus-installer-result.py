"""Require the Patronus installer scenario to execute successfully."""

import sys
import xml.etree.ElementTree as ET
from pathlib import Path


def main():
    reports = list(Path(sys.argv[1]).glob("TEST-*.PatronusInstallerITCase.xml"))
    if len(reports) != 1:
        print(f"::error::Patronus installer: expected one report, found {len(reports)}")
        return 1

    cases = ET.parse(reports[0]).findall("testcase")
    if len(cases) != 1:
        print(f"::error::Patronus installer: expected one scenario, found {len(cases)}")
        return 1
    if any(cases[0].find(outcome) is not None for outcome in ("skipped", "failure", "error")):
        print("::error::Patronus installer scenario did not pass")
        return 1
    print("Patronus installer scenario passed")
    return 0


if __name__ == "__main__":
    sys.exit(main())
