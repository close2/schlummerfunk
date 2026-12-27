#!/usr/bin/env python3
"""Makes Localizable.strings of the iPhone app from the texts of the Android app, so that both say the same."""
import os
import re
import sys
import xml.etree.ElementTree as ET

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
SOURCES = {"en": "android/app/src/main/res/values/strings.xml", "de": "android/app/src/main/res/values-de/strings.xml"}


def text(element):
    t = element.text or ""
    # Android: \n, \', \", \@, \?; quotes around a text keep its spaces.
    t = t.strip()
    if len(t) >= 2 and t[0] == '"' and t[-1] == '"':
        t = t[1:-1]
    t = re.sub(r"\\(.)", lambda m: {"n": "\n", "t": "\t"}.get(m.group(1), m.group(1)), t)
    # %1$s and %s become %1$@ and %@; numbers stay.
    t = re.sub(r"%(\d+\$)?s", lambda m: "%" + (m.group(1) or "") + "@", t)
    return t


def quote(t):
    return t.replace("\\", "\\\\").replace('"', '\\"').replace("\n", "\\n").replace("\t", "\\t")


def main():
    out = sys.argv[1] if len(sys.argv) > 1 else os.path.join(ROOT, "ios/App/Resources")
    english = {}
    for language, source in SOURCES.items():
        tree = ET.parse(os.path.join(ROOT, source))
        lines = ["/* Made by ios/tools/strings.py from %s. Do not edit. */" % source]
        texts = dict(english)  # what is not translated stays English
        for s in tree.getroot().findall("string"):
            texts[s.get("name")] = text(s)
        if language == "en":
            english = texts
        for name, value in texts.items():
            lines.append('"%s" = "%s";' % (name, quote(value)))
        folder = os.path.join(out, language + ".lproj")
        os.makedirs(folder, exist_ok=True)
        with open(os.path.join(folder, "Localizable.strings"), "w", encoding="utf-8") as f:
            f.write("\n".join(lines) + "\n")


if __name__ == "__main__":
    main()
