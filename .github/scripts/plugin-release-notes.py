#!/usr/bin/env python3
"""Adds a section for a version to the plugin's change notes (plugin.xml), unless one was written by hand.

Usage: plugin-release-notes.py <plugin.xml> <version> <previous tag or empty>

The section lists the features and fixes (conventional commits, feat and fix) since the previous plugin release in
the folders the plugin is built from. A section that already starts the notes for this version is kept as written.
"""
import html
import re
import subprocess
import sys

PATHS = ["plugin", "core", "daemon", "runtime-js", "sim-helper"]
path, version, previous = sys.argv[1], sys.argv[2], (sys.argv[3] if len(sys.argv) > 3 else "")

text = open(path, encoding="utf-8").read()
start = re.search(r"<change-notes>\s*<!\[CDATA\[", text)
if not start:
    sys.exit(f"No <change-notes><![CDATA[ in {path}")
if re.match(r"\s*<p><b>" + re.escape(version) + r"</b>", text[start.end():]):
    print(f"The change notes already have a section for {version}: kept as written.")
    sys.exit(0)

span = f"{previous}..HEAD" if previous else "HEAD"
subjects = subprocess.run(["git", "log", "--no-merges", "--format=%s", span, "--", *PATHS],
                          check=True, capture_output=True, text=True).stdout.splitlines()
pattern = re.compile(r"^(feat|fix)(\([^)]*\))?!?:\s*(.+)$")
features, fixes = [], []
for subject in subjects:
    match = pattern.match(subject)
    if match:
        (features if match.group(1) == "feat" else fixes).append(html.escape(match.group(3)))

items = [f"      <li>{line}</li>" for line in features] + [f"      <li>Fixed: {line}</li>" for line in fixes]
if not items:
    items = ["      <li>Released with the other Dockside packages, without changes of its own.</li>"]
section = f"\n    <p><b>{version}</b></p>\n    <ul>\n" + "\n".join(items) + "\n    </ul>"
open(path, "w", encoding="utf-8").write(text[:start.end()] + section + text[start.end():])
print(f"Added a section for {version} to the change notes: {len(features)} features, {len(fixes)} fixes.")
