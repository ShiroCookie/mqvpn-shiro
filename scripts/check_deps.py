#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Lists every Gradle dependency of android/ with the newest stable version ("*" = newer one exists).

Rust: `cargo update --dry-run` and `cargo audit` in wg/, linux-gui/ and webui/.
"""
import concurrent.futures as cf
import pathlib
import re
import urllib.request

REPOS = (
    "https://dl.google.com/dl/android/maven2/",
    "https://maven-central.storage-download.googleapis.com/maven2/",
    "https://plugins.gradle.org/m2/",
)


def newest(dep):
    group, name = dep
    found = []
    for repo in REPOS:
        url = f"{repo}{group.replace('.', '/')}/{name}/maven-metadata.xml"
        try:
            xml = urllib.request.urlopen(url, timeout=20).read().decode()
        except OSError:
            continue  # not in this repository
        found += re.findall(r"<version>([\d.]+)</version>", xml)
    return max(found, key=lambda v: [int(x) for x in v.split(".") if x], default="?")


used = {}
android = pathlib.Path(__file__).resolve().parent.parent / "android"
for f in android.glob("**/build.gradle.kts"):
    s = f.read_text()
    for g, a, v in re.findall(r'"([\w.\-]+):([\w.\-]+):([\w.\-]+)"', s):
        used[(g, a)] = v
    for i, v in re.findall(r'id\("([\w.\-]+)"\) version "([\w.\-]+)"', s):
        used[(i, i + ".gradle.plugin")] = v

deps = sorted(used)
with cf.ThreadPoolExecutor(12) as pool:
    for dep, new in zip(deps, pool.map(newest, deps)):
        print("*" if new not in ("?", used[dep]) else " ", ":".join(dep), used[dep], "->", new)
