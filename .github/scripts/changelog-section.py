#!/usr/bin/env python3
"""Prints one version's section of a release-it CHANGELOG.md (without its heading): the release's notes."""
import re
import sys

path, version = sys.argv[1], sys.argv[2]
try:
    lines = open(path, encoding="utf-8").read().splitlines()
except FileNotFoundError:
    lines = []
out, inside = [], False
for line in lines:
    heading = re.match(r"^##\s+\[?([^\]\s]+)\]?", line)
    if heading:
        if inside:
            break
        inside = heading.group(1) == version
        continue
    if inside:
        out.append(line)
print("\n".join(out).strip() or "No notable changes.")
