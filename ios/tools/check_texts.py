#!/usr/bin/env python3
"""Fails if the iPhone app uses a text that exists in no table, or if the two languages differ in their keys."""
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RES = os.path.join(ROOT, "App/Resources")


def keys(path):
    with open(path, encoding="utf-8") as f:
        return set(re.findall(r'^"([^"]+)"\s*=', f.read(), re.M))


def main():
    tables = {lang: {t: keys(os.path.join(RES, lang + ".lproj", t + ".strings")) for t in ("Localizable", "Extra")} for lang in ("en", "de")}
    problems = []
    for t in ("Localizable", "Extra"):
        for k in sorted(tables["en"][t] ^ tables["de"][t]):
            problems.append("%s: %s is missing in one language" % (t, k))
    known = tables["en"]["Localizable"] | tables["en"]["Extra"]
    for folder, _, files in os.walk(os.path.join(ROOT, "App/Sources")):
        for name in files:
            if not name.endswith(".swift"):
                continue
            with open(os.path.join(folder, name), encoding="utf-8") as f:
                text = f.read()
            # Also the keys inside L(a ? "x" : "y"), and prefixes like "kind_" that get their end later.
            for call in re.findall(r'\bL\(((?:[^()]|\([^()]*\))*)\)', text):
                first = re.split(r',(?![^()]*\))', call)[0]
                first = re.sub(r'[=!]=\s*"[^"]*"', '', first)  # a comparison is no key
                for k in re.findall(r'"([a-z0-9_]+)"', first):
                    if k.endswith("_"):
                        if not any(x.startswith(k) for x in known):
                            problems.append("%s: no text starts with %s" % (name, k))
                    elif k not in known:
                        problems.append("%s: unknown text %s" % (name, k))
    for p in problems:
        print(p)
    sys.exit(1 if problems else 0)


if __name__ == "__main__":
    main()
