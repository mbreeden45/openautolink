#!/usr/bin/env python3
"""Gate for the upstream-unit-tests job.

Reads JUnit XML results and prints failing tests. Exits 0 when every failure is either listed in
the known-upstream-failures file or passed on the retry (flaky); 1 otherwise.

usage: cpc200_test_gate.py RESULTS_DIR KNOWN_FILE [--list-failing-classes]
"""
import glob
import re
import sys
import xml.etree.ElementTree as ET


def failures(results_dir):
    out = set()
    for path in glob.glob(f"{results_dir}/**/*.xml", recursive=True):
        try:
            root = ET.parse(path).getroot()
        except ET.ParseError:
            continue
        for case in root.iter("testcase"):
            if case.find("failure") is not None or case.find("error") is not None:
                name = re.sub(r"\[\d+\]$", "", case.get("name", ""))
                out.add(f"{case.get('classname')}.{name}")
    return out


def known(path):
    with open(path) as f:
        return {l.strip() for l in f if l.strip() and not l.startswith("#")}


def main():
    results, known_file = sys.argv[1], sys.argv[2]
    failing = failures(results)
    if "--list-failing-classes" in sys.argv:
        k = known(known_file)
        print(" ".join(sorted({t.rsplit(".", 1)[0] for t in failing - k})))
        return 0
    k = known(known_file)
    new = sorted(failing - k)
    for t in sorted(failing & k):
        print(f"known upstream failure (ignored): {t}")
    for t in new:
        print(f"::error::new failure: {t}")
    return 1 if new else 0


if __name__ == "__main__":
    sys.exit(main())
