#!/usr/bin/env python3
"""Fail unless every test ran. Maven reports success when tests are skipped or missing, so CI runs this afterwards.

Usage: scripts/check-tests-ran.py [project directory]
"""
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

project = Path(sys.argv[1] if len(sys.argv) > 1 else ".")
sources = project / "src/test/java"
problems = []
ran = {}

for report in sorted((project / "target/surefire-reports").glob("TEST-*.xml")):
    suite = ET.parse(report).getroot()
    tests, skipped = int(suite.get("tests")), int(suite.get("skipped"))
    ran[suite.get("name")] = tests - skipped
    if skipped:
        problems.append(f"{suite.get('name')}: {skipped} of {tests} tests skipped")

if not ran:
    problems.append("no test reports found")

integration_classes = 0
for source in sorted(sources.glob("**/integration/*Test.java")):
    if re.search(r"^abstract class ", source.read_text(encoding="utf-8"), re.MULTILINE):
        continue  # shared base class, has no tests of its own
    integration_classes += 1
    name = ".".join(source.relative_to(sources).with_suffix("").parts)
    if ran.get(name, 0) == 0:
        problems.append(f"{name}: integration test did not run")
if integration_classes == 0:
    problems.append("no integration test classes found")

if problems:
    sys.exit("Tests did not all run:\n  " + "\n  ".join(problems))
print(f"{sum(ran.values())} tests ran in {len(ran)} classes, none skipped, including {integration_classes} integration classes")
