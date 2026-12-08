#!/usr/bin/env python3
"""check_core_release.py — has construct-core published an API this app is not on yet?

construct-core.lock pairs this app with one published core build (scripts/fetch_core.sh). Every
merge to construct-core's main publishes another, and while the core is being refactored that is
several a day; most change nothing outside the core. So "a newer build is out" is noise, and the
question this answers is narrower: does the newest build export a different API than ours? Then
the app has work to do — move the lock in its own PR — and whoever builds should hear it.

The API is compared through the Swift bindings each build publishes beside the Android archive
(`construct-core-ios-bindings.tar.gz`, a few hundred kilobytes): both platforms' bindings are
generated from one UDL, so equal Swift bindings mean an equal exported API, and nobody downloads
two Android archives with their libraries to find out.

  latest              print the answer (scripts/verify.sh); never fails — no network, no verdict
  issue [--dry-run]   scheduled (core-release.yml): one issue while the answer is "move", closed
                      when the lock catches up, so a team hears it once and not per build
  self-test

The twin of construct-apple's scripts/check_core_pin.py `latest` and `issue`.
"""

import hashlib
import io
import json
import os
import re
import subprocess
import sys
import tarfile
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LOCK = ROOT / "construct-core.lock"
REPO = "konstruct-msg/construct-core"
API_ASSET = "construct-core-ios-bindings.tar.gz"
API_FILES = ("construct_core.swift", "construct_coreFFI.h")
LABEL = "construct-core"
ISSUE_PREFIX = "construct-core release: "


class Failure(Exception):
    pass


# ── pure parts (self-test covers these) ──────────────────────────────────────────────────────────

def parse_stamp(stamp):
    m = re.fullmatch(r"v?(\d+)\.(\d+)\.(\d+)\+([0-9a-f]{12})", stamp.strip())
    return ((int(m[1]), int(m[2]), int(m[3])), m[4]) if m else None


def newest(releases):
    """The newest build: the highest version, and of one version's builds the latest published."""
    builds = []
    for r in releases:
        if r.get("draft"):
            continue
        parsed = parse_stamp(r.get("tag_name", ""))
        if parsed:
            builds.append((parsed[0], r.get("published_at") or "", r["tag_name"].lstrip("v")))
    return max(builds)[2] if builds else None


def verdict(locked, top, same_api):
    """`current`, `same-api` (newer, nothing to do) or `move`. `same_api` is asked only when needed."""
    if top is None or top == locked or parse_stamp(top)[0] < parse_stamp(locked)[0]:
        return "current"
    return "same-api" if same_api() else "move"


def api_fingerprint(archive):
    out = {}
    with tarfile.open(fileobj=io.BytesIO(archive), mode="r:gz") as tar:
        for name in API_FILES:
            out[name] = hashlib.sha256(tar.extractfile(tar.getmember(f"ios/{name}")).read()).hexdigest()
    return out


# ── I/O ──────────────────────────────────────────────────────────────────────────────────────────

def locked_stamp():
    for line in LOCK.read_text().splitlines():
        if line.startswith("CONSTRUCT_CORE_VERSION="):
            stamp = line.split("=", 1)[1].strip()
            if parse_stamp(stamp):
                return stamp
    raise Failure("construct-core.lock names no core stamp")


def get(url, timeout):
    req = urllib.request.Request(url, headers={"User-Agent": "construct-android-core-release"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read()


def newest_release(timeout):
    """Through `gh` when signed in: GitHub gives an anonymous address 60 API calls an hour."""
    path = f"repos/{REPO}/releases?per_page=50"
    try:
        out = subprocess.run(["gh", "api", path], capture_output=True, text=True, timeout=timeout)
        if out.returncode == 0:
            return newest(json.loads(out.stdout))
    except (OSError, subprocess.TimeoutExpired):
        pass
    try:
        return newest(json.loads(get(f"https://api.github.com/{path}", timeout)))
    except urllib.error.HTTPError as e:
        raise Failure(f"GitHub refused the release list ({e.code} {e.reason})")


def fingerprint_of(stamp, timeout):
    try:
        return api_fingerprint(get(f"https://github.com/{REPO}/releases/download/v{stamp}/{API_ASSET}", timeout))
    except urllib.error.HTTPError as e:
        raise Failure(f"construct-core {stamp} published no {API_ASSET} ({e.code})")


def ask(timeout):
    locked = locked_stamp()
    top = newest_release(timeout)
    return locked, top, verdict(locked, top, lambda: fingerprint_of(top, timeout) == fingerprint_of(locked, timeout))


# ── commands ─────────────────────────────────────────────────────────────────────────────────────

def cmd_latest():
    try:
        locked, top, v = ask(timeout=8)
    except (OSError, Failure, ValueError) as e:
        print(f"core-release: not checked ({e})")
        return 0
    if v == "current":
        print(f"core-release: construct-core {locked} is the newest build")
    elif v == "same-api":
        print(f"core-release: construct-core {top} is out with the same API as {locked} — nothing to move")
    else:
        print(f"core-release: construct-core {top} is out and its API differs from {locked}: "
              f"move to it in its own PR — scripts/fetch_core.sh {top}")
    return 0


def gh(*args, check=True):
    return subprocess.run(["gh", *args], check=check, capture_output=True, text=True).stdout


def cmd_issue(dry_run):
    locked, top, v = ask(timeout=30)
    print(f"core-release: lock {locked}, newest {top}: {v}")
    if dry_run:
        return 0
    gh("label", "create", LABEL, "--color", "BFD4F2",
       "--description", "construct-core published an API this app is not on yet", check=False)
    mine = [i for i in json.loads(gh("issue", "list", "--label", LABEL, "--state", "open",
                                     "--json", "number,title", "--limit", "50"))
            if i["title"].startswith(ISSUE_PREFIX)]
    if v != "move":
        for i in mine:
            gh("issue", "close", str(i["number"]), "--comment",
               f"construct-core.lock is on {locked}; the newest build ({top}) asks nothing more.")
        return 0
    title = f"{ISSUE_PREFIX}{top} changes the API (app on {locked})"
    body = (
        f"construct-core published **{top}**, and its exported API differs from that of **{locked}**, "
        f"which `construct-core.lock` pins. Work that needs the new API waits for the move.\n\n"
        f"- Release: https://github.com/{REPO}/releases/tag/v{top}\n"
        f"- Changes: https://github.com/{REPO}/compare/{parse_stamp(locked)[1]}...{parse_stamp(top)[1]}\n"
        f"- To move, in one PR: `scripts/fetch_core.sh {top}`, fix what the new API breaks, "
        f"`scripts/verify.sh --device`.\n\n"
        f"Kept current by `.github/workflows/core-release.yml`; closes itself when the lock catches up."
    )
    if any(i["title"] == title for i in mine):
        return 0
    if mine:
        n = str(mine[0]["number"])
        gh("issue", "edit", n, "--title", title, "--body", body)
        gh("issue", "comment", n, "--body", f"construct-core moved on to {top}.")
    else:
        gh("issue", "create", "--title", title, "--body", body, "--label", LABEL)
    return 0


def self_test():
    a, b = "0.86.0+678d69af0339", "0.86.0+2935e6c37b3b"
    assert parse_stamp(a) == ((0, 86, 0), "678d69af0339") and parse_stamp("0.86.0") is None
    rel = lambda tag, at, draft=False: {"tag_name": "v" + tag, "published_at": at, "draft": draft}
    assert newest([rel(a, "2026-12-03T14"), rel(b, "2026-12-03T16"), rel("0.85.0+3480f65f1e67", "2026-12-03T18")]) == b
    assert newest([rel("0.87.0+aaaaaaaaaaaa", "2026-12-04", draft=True), rel(a, "2026-12-03")]) == a
    assert newest([rel("0.9.0+bbbbbbbbbbbb", "x"), rel("0.10.0+cccccccccccc", "a")]) == "0.10.0+cccccccccccc"

    def never():
        raise AssertionError("asked about the API when nothing newer is out")
    assert verdict(a, a, never) == "current"
    assert verdict(a, None, never) == "current"
    assert verdict("0.87.0+dddddddddddd", a, never) == "current"
    assert verdict(a, b, lambda: True) == "same-api"
    assert verdict(a, "0.87.0+dddddddddddd", lambda: False) == "move"

    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w:gz") as tar:
        for name in API_FILES:
            info = tarfile.TarInfo(f"ios/{name}")
            info.size = len(name)
            tar.addfile(info, io.BytesIO(name.encode()))
    assert api_fingerprint(buf.getvalue()) == {n: hashlib.sha256(n.encode()).hexdigest() for n in API_FILES}
    print("check_core_release self-test: ok")
    return 0


if __name__ == "__main__":
    cmd = sys.argv[1] if len(sys.argv) > 1 else "latest"
    try:
        if cmd == "latest":
            sys.exit(cmd_latest())
        if cmd == "issue":
            sys.exit(cmd_issue(dry_run="--dry-run" in sys.argv))
        if cmd == "self-test":
            sys.exit(self_test())
    except Failure as e:
        print(f"error: {e}")
        sys.exit(1)
    sys.exit(f"usage: {sys.argv[0]} latest | issue [--dry-run] | self-test")
