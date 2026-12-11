#!/usr/bin/env python3
"""Dependency gate on the GitHub Advisory Database that needs only read access.

Runs on every pull request, including those from forks: fork PRs get a read-only token and
cannot submit a dependency snapshot, so actions/dependency-review-action has nothing to compare.

1. Reads the Gradle dependency graph generated in this job (DEPENDENCY_GRAPH_REPORT_DIR).
2. Reads the default branch SBOM (GitHub dependency graph) as the baseline.
3. Packages whose exact version is not in the baseline are "introduced by the PR", the same rule
   as the dependency review. They are checked against the global advisories API (reviewed GitHub
   advisories). HIGH/CRITICAL fail the job.

Fails closed: an empty graph, an unreadable baseline or an API error fail the job.
Standard library only; GITHUB_TOKEN and GITHUB_REPOSITORY come from the workflow.
"""
import glob
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request

API = os.environ.get("GITHUB_API_URL", "https://api.github.com")
TOKEN = os.environ["GITHUB_TOKEN"]
REPO = os.environ["GITHUB_REPOSITORY"]
SEVERITIES = {"high", "critical"}
BATCH = 100


def request(path, params=None):
    """GET with pagination; returns (items or object, status)."""
    url = f"{API}{path}"
    if params:
        url += "?" + urllib.parse.urlencode(params)
    items = None
    while url:
        req = urllib.request.Request(url, headers={
            "Authorization": f"Bearer {TOKEN}",
            "Accept": "application/vnd.github+json",
            "X-GitHub-Api-Version": "2022-11-28",
        })
        with urllib.request.urlopen(req, timeout=60) as resp:
            body = json.load(resp)
            link = resp.headers.get("Link", "")
        if not isinstance(body, list):
            return body
        items = (items or []) + body
        url = next((part.split(";")[0].strip(" <>") for part in link.split(",")
                    if 'rel="next"' in part), None)
    return items or []


def parse_maven_purl(purl):
    """pkg:maven/group/artifact@version?qualifiers -> ("group:artifact", "version")."""
    if not purl or not purl.startswith("pkg:maven/"):
        return None
    body = purl[len("pkg:maven/"):].split("?", 1)[0].split("#", 1)[0]
    if "@" not in body:
        return None
    coords, version = body.rsplit("@", 1)
    parts = [urllib.parse.unquote(p) for p in coords.split("/")]
    if len(parts) != 2 or not all(parts) or not version:
        return None
    return f"{parts[0]}:{parts[1]}", urllib.parse.unquote(version)


def head_packages(report_dir):
    files = glob.glob(os.path.join(report_dir, "**", "*.json"), recursive=True)
    packages = set()
    for path in files:
        with open(path, encoding="utf-8") as handle:
            graph = json.load(handle)
        for manifest in graph.get("manifests", {}).values():
            for dep in manifest.get("resolved", {}).values():
                parsed = parse_maven_purl(dep.get("package_url"))
                if parsed:
                    packages.add(parsed)
    return files, packages


def baseline_packages():
    sbom = request(f"/repos/{REPO}/dependency-graph/sbom")["sbom"]
    packages = set()
    for package in sbom.get("packages", []):
        for ref in package.get("externalRefs", []):
            if ref.get("referenceType") == "purl":
                parsed = parse_maven_purl(ref.get("referenceLocator"))
                if parsed:
                    packages.add(parsed)
    return packages


def advisories_for(batch):
    return request("/advisories", {
        "type": "reviewed",
        "ecosystem": "maven",
        "affects": ",".join(f"{name}@{version}" for name, version in sorted(batch)),
        "per_page": 100,
    })


def main():
    report_dir = os.environ.get("DEPENDENCY_GRAPH_REPORT_DIR", "dependency-graph-reports")
    files, head = head_packages(report_dir)
    if not head:
        print(f"::error::No Gradle dependency graph found in {report_dir} ({len(files)} files); failing closed.")
        return 1
    try:
        base = baseline_packages()
    except urllib.error.HTTPError as error:
        if error.code != 404:
            raise
        print("::warning::Default branch has no dependency graph yet; checking every dependency of the PR.")
        base = set()
    introduced = sorted(head - base)
    print(f"Dependencies in the PR: {len(head)}; baseline: {len(base)}; new or changed: {len(introduced)}")

    findings = {}
    single_cache = {}
    for start in range(0, len(introduced), BATCH):
        batch = introduced[start:start + BATCH]
        by_name = {}
        for name, version in batch:
            by_name.setdefault(name, []).append(version)
        for advisory in advisories_for(batch):
            if advisory.get("severity") not in SEVERITIES:
                continue
            names = {v.get("package", {}).get("name") for v in advisory.get("vulnerabilities", [])}
            # The API matched at least one package@version of the batch; pin down which one.
            for name in names & by_name.keys():
                for version in by_name[name]:
                    key = (name, version)
                    if key not in single_cache:
                        single_cache[key] = {a["ghsa_id"] for a in advisories_for([key])}
                    if advisory["ghsa_id"] in single_cache[key]:
                        findings.setdefault(key, {})[advisory["ghsa_id"]] = (
                            advisory["severity"], advisory.get("summary", ""))

    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    lines = ["## Dependency review (GitHub Advisory Database)", ""]
    if not findings:
        lines.append(f"No HIGH/CRITICAL advisory in the {len(introduced)} new or changed dependencies.")
    else:
        lines.append("| Dependency | Advisory | Severity | Summary |")
        lines.append("|---|---|---|---|")
        for (name, version), advisories in sorted(findings.items()):
            for ghsa, (severity, text) in sorted(advisories.items()):
                lines.append(f"| `{name}@{version}` | [{ghsa}](https://github.com/advisories/{ghsa}) "
                             f"| {severity} | {text.replace('|', '/')} |")
                print(f"::error::{name}@{version}: {ghsa} ({severity}) {text}")
    if summary:
        with open(summary, "a", encoding="utf-8") as handle:
            handle.write("\n".join(lines) + "\n")
    print("\n".join(lines))
    return 1 if findings else 0


if __name__ == "__main__":
    sys.exit(main())
