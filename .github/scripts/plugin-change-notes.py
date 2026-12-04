#!/usr/bin/env python3
"""Prints the plugin's change notes from plugin.xml (HTML, which GitHub renders): the release's notes."""
import re
import sys

text = open(sys.argv[1], encoding="utf-8").read()
match = re.search(r"<change-notes>\s*<!\[CDATA\[(.*?)\]\]>\s*</change-notes>", text, re.S)
# Without the indentation: four spaces would make it a code block in Markdown.
print("\n".join(line.strip() for line in (match.group(1) if match else "").strip().splitlines()) or "No change notes.")
