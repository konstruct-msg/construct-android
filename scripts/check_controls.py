#!/usr/bin/env python3
"""check_controls.py — a control says what it is. Android twin of iOS scripts/check_controls.py.

  scripts/check_controls.py             the check: exit 1 and a line per control that fails
  scripts/check_controls.py self-test   the check finds what it must and nothing else

A screen reader said nothing at all for the scan button, and "on, switch" for each switch of
Security, because the words stood in the row and the switch beside them. Neither is visible on
screen or in a unit test, so three rules are held here:

  name    an IconButton holds an icon with a description, or text
  switch  a Switch, Checkbox or RadioButton takes no tap of its own (onCheckedChange = null): its
          row does, with Modifier.toggleable / selectable, and is read as one control
  id      a description never falls back to an account's identifier: it was read out letter by letter
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent / "app/src/main/java"
BUTTON = re.compile(r"\b(?:\w*IconButton|FloatingActionButton)\s*(?=[({])")
SWITCH = re.compile(r"\b(?:Switch|Checkbox|RadioButton)\(")
SPOKEN_ID = re.compile(r"contentDescription\s*=[^\n]*\b(?:\w+Id|id)\b")
NULL_NAME = re.compile(r"contentDescription\s*=\s*null\b")
NAME = re.compile(r"contentDescription\s*=|\bstringResource\(|\bText\(|\bdescription\b")
HANDLER = re.compile(r"\bon(?:CheckedChange|Click)\s*=(?!\s*null\b)")


def masked(src):
    """The source with comments and the insides of strings blanked, same length."""
    blank = lambda m: re.sub(r"[^\n\"]", " ", m[0])
    return re.sub(r'""".*?"""|"(?:\\.|[^"\\\n])*"|//[^\n]*|/\*.*?\*/', blank, src, flags=re.S)


def end_of(src, start):
    """Where the bracket that opens at `start` closes."""
    depth = 0
    for i in range(start, len(src)):
        depth += (src[i] in "({[") - (src[i] in ")}]")
        if depth == 0:
            return i + 1
    return len(src)


def call(src, start):
    """The arguments that open at `start`, with the trailing lambda."""
    end = end_of(src, start)
    lambda_ = re.compile(r"\s*\{").match(src, end)
    return src[start:end_of(src, lambda_.end() - 1) if src[start] == "(" and lambda_ else end]


def problems(src):
    src = masked(src)
    line = lambda i: src.count("\n", 0, i) + 1
    for m in BUTTON.finditer(src):
        if re.search(r"\bfun\s+$", src[:m.start()]):
            continue
        if not NAME.search(NULL_NAME.sub("", call(src, m.end()))):
            yield line(m.start()), "name: an icon button without a description"
    for m in SWITCH.finditer(src):
        if HANDLER.search(call(src, m.end() - 1)):
            yield line(m.start()), "switch: takes the tap itself; the row must (Modifier.toggleable)"
    for m in SPOKEN_ID.finditer(src):
        yield line(m.start()), "id: a screen reader would spell an identifier"


def self_test():
    bad = {
        'IconButton(onClick = f) { Icon(I.Add, contentDescription = null) }': "name",
        'IconButton(onClick = f) { Icon(I.Add, null) }': "name",
        'IconButton(f) { /* stringResource( */ Icon(I.Add, null) }': "name",
        'Switch(checked = a, onCheckedChange = { a = it })': "switch",
        'Checkbox(\n  checked = a,\n  onCheckedChange = f,\n)': "switch",
        'RadioButton(selected = a, onClick = f)': "switch",
        'Image(b, contentDescription = displayName.ifEmpty { userId })': "id",
    }
    good = [
        'IconButton(onClick = f) { Icon(I.Add, contentDescription = stringResource(R.string.add)) }',
        'IconButton(onClick = f) { Icon(I.Add, stringResource(R.string.add)) }',
        'IconButton(onClick = f) { Text("+") }',
        'Switch(checked = a, onCheckedChange = null)',
        'RadioButton(selected = a, onClick = null)',
        '// Switch(checked = a, onCheckedChange = f)',
        'Image(b, contentDescription = displayName)',
        'fun MyIconButton(onClick: () -> Unit) {}',
    ]
    for src, rule in bad.items():
        found = [text for _, text in problems(src)]
        assert len(found) == 1 and found[0].startswith(rule), (src, found)
    for src in good:
        assert not list(problems(src)), src
    print("check_controls self-test: ok")


def main():
    files = sorted(ROOT.rglob("*.kt"))
    assert files, f"no sources under {ROOT}"
    count = 0
    for path in files:
        for line, text in problems(path.read_text()):
            count += 1
            print(f"{path.relative_to(ROOT)}:{line}: {text}")
    print(f"controls: {count} problem(s) in {len(files)} files")
    return 1 if count else 0


if __name__ == "__main__":
    sys.exit(self_test() if sys.argv[1:] == ["self-test"] else main())
