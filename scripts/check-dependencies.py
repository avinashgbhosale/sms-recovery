#!/usr/bin/env python3
"""Checks every artifact Gradle resolves (app, tests and build tools) against the OSV database.

Reads gradle/verification-metadata.xml, so regenerate that first when versions change:
    ./gradlew --write-verification-metadata sha256 testDebugUnitTest assembleRelease lintRelease
"""
import json
import re
import sys
import urllib.request

metadata = open("gradle/verification-metadata.xml").read()
components = sorted(set(re.findall(r'<component group="([^"]+)" name="([^"]+)" version="([^"]+)"', metadata)))
queries = [{"package": {"ecosystem": "Maven", "name": f"{g}:{n}"}, "version": v} for g, n, v in components]

found = {}
for i in range(0, len(queries), 200):
    request = urllib.request.Request(
        "https://api.osv.dev/v1/querybatch",
        json.dumps({"queries": queries[i:i + 200]}).encode(),
        {"Content-Type": "application/json"},
    )
    results = json.load(urllib.request.urlopen(request))["results"]
    for component, result in zip(components[i:i + 200], results):
        if result.get("vulns"):
            found[":".join(component)] = [v["id"] for v in result["vulns"]]

print(f"{len(components)} artifacts checked, {len(found)} with known vulnerabilities")
for name, ids in found.items():
    print(f"  {name}: {', '.join(ids)}")
sys.exit(1 if found else 0)
