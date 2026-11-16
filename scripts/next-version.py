#!/usr/bin/env python3
"""VERSION sets the minimum; published vMAJOR.MINOR.PATCH tags drive patch bumps."""
import pathlib
import re
import subprocess
import sys

PATTERN = re.compile(r"(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)")


def parse(value):
    match = PATTERN.fullmatch(value)
    return tuple(map(int, match.groups())) if match else None


def git(*args):
    return subprocess.check_output(["git", *args], text=True).splitlines()


def release_versions():
    return [v for tag in git("tag", "--list", "v*") if (v := parse(tag[1:]))]


def next_version():
    base = parse(pathlib.Path("VERSION").read_text().strip())
    if base is None:
        raise SystemExit("VERSION must contain MAJOR.MINOR.PATCH without leading zeros")
    # Re-running a commit must not allocate a second release version.
    current = [v for tag in git("tag", "--points-at", "HEAD") if tag.startswith("v") and (v := parse(tag[1:]))]
    if current:
        return max(current)
    versions = release_versions()
    if not versions or max(versions) < base:
        return base
    major, minor, patch = max(versions)
    return major, minor, patch + 1


if __name__ == "__main__":
    version = next_version()
    if sys.argv[1:] == ["--latest"]:
        versions = release_versions()
        print(str(not versions or version >= max(versions)).lower())
    elif sys.argv[1:]:
        raise SystemExit("Usage: next-version.py [--latest]")
    else:
        print(".".join(map(str, version)))
