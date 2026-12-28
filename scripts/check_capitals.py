#!/usr/bin/env python3
"""check_capitals.py — a text on a line of its own starts with a capital, in every language.

  scripts/check_capitals.py             the check: exit 1 and a line per text that fails
  scripts/check_capitals.py self-test   the check finds what it must and nothing else

Until 2026-12-28 a quarter of the buttons and titles were left in the lower case of the first,
terminal-like design, and five places in code lowered a text themselves: "change photo" stood above
"Cancel". Twin of the check in iOS scripts/check_localization.sh. A text that goes on from something
said before it goes into MID_SENTENCE, with what comes before.
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent / "app/src/main"
MID_SENTENCE = set()
ENTRY = re.compile(r'<string name="([^"]+)"[^>]*>(.*?)</string>|<item quantity="(\w+)">(.*?)</item>', re.S)
START = re.compile(r"(?:&gt;\s*)?([^\W\d_])")
LOWERED = re.compile(r"(?:stringResource\([^()]*\)|\blabel)\.lowercase\(\)")


def small(value):
    m = START.match(value)
    return bool(m) and m[1].islower() and not re.match(r"\w+://", value)


def texts(xml):
    xml = re.sub(r"<!--.*?-->", lambda m: re.sub(r"[^\n]", " ", m[0]), xml, flags=re.S)
    for m in ENTRY.finditer(xml):
        name, value = m[1] or m[3], m[2] if m[1] else m[4]
        if name not in MID_SENTENCE and small(value):
            yield xml.count("\n", 0, m.start()) + 1, f"{name} starts in lower case: {value}"


def lowered(src):
    for m in LOWERED.finditer(src):
        yield src.count("\n", 0, m.start()) + 1, "a text for the screen is put in lower case"


def self_test():
    s = '<string name="a">{}</string>'
    for bad in ("edit", "изменить", "&gt; changes"):
        assert len(list(texts(s.format(bad)))) == 1, bad
    assert len(list(texts('<item quantity="one">message</item>'))) == 1
    for good in ("Edit", "%d files", "30 days", "&gt; Changes", "konstruct://add", "日本"):
        assert not list(texts(s.format(good))), good
    assert not list(texts("<!-- " + s.format("edit") + " -->"))
    assert len(list(lowered("Text(stringResource(R.string.a).lowercase())\nText(label.lowercase())"))) == 2
    assert not list(lowered("name.lowercase()"))
    print("check_capitals self-test: ok")


def main():
    files = sorted(ROOT.glob("res/values*/strings.xml"))
    code = sorted(ROOT.glob("java/**/*.kt"))
    assert files and code, f"no sources under {ROOT}"
    count = 0
    for path, rule in [(p, texts) for p in files] + [(p, lowered) for p in code]:
        for line, text in rule(path.read_text(encoding="utf-8")):
            count += 1
            print(f"{path.relative_to(ROOT)}:{line}: {text}")
    print(f"capitals: {count} problem(s) in {len(files)} string files")
    return 1 if count else 0


if __name__ == "__main__":
    sys.exit(self_test() if sys.argv[1:] == ["self-test"] else main())
