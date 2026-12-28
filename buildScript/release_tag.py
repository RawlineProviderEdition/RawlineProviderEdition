"""Normalize public release tags and enforce strictly monotonic Android versionCode."""
import json
import os
import re
import subprocess
import urllib.request
from pathlib import Path
from release_assets import embedded_manifest

PROVIDER_TAG_PREFIX = "provider-v"
DOCUMENTATION_SUFFIXES = (".md", ".markdown", ".mdown", ".mkd")
DOCUMENTATION_ROOTS = ("docs/",)
NON_RELEASE_FILES = {
    ".gitignore",
    ".gitattributes",
    ".editorconfig",
    "copying",
    "licence",
    "license",
    "notice",
}


def is_release_relevant_path(path):
    """Return False for documentation and repository housekeeping files that do not change the app."""
    normalized = path.strip().replace("\\", "/")
    while normalized.startswith("./"):
        normalized = normalized[2:]
    lower = normalized.lower()
    if not lower:
        return False
    if lower.endswith(DOCUMENTATION_SUFFIXES) or lower.startswith(DOCUMENTATION_ROOTS):
        return False
    name = lower.rsplit("/", 1)[-1]
    if name in NON_RELEASE_FILES or name.startswith(("license.", "licence.", "copying.", "notice.")):
        return False
    return True


def has_release_relevant_changes(paths):
    return any(is_release_relevant_path(path) for path in paths)


def previous_provider_release_sha(releases):
    for release in releases:
        if release.get("draft"):
            continue
        if not (release.get("tag_name") or "").startswith(PROVIDER_TAG_PREFIX):
            continue
        manifest = release.get("_manifest")
        if manifest is None:
            manifest = embedded_manifest(release.get("body") or "")
        sha = ((manifest or {}).get("sourceCommitSha") or "").strip()
        if sha:
            return sha
    return ""


def version_key(value):
    match = re.fullmatch(r"(?:rawline-|provider-v|v)?(\d+)\.(\d+)(?:\.(\d+))?(?:-(beta|rc)\.?(\d+))?(?:-[0-9a-fA-F]{7,40})?", value)
    if not match:
        raise ValueError("Unsupported release version: " + value)
    major, minor, patch, stage, number = match.groups()
    return (int(major), int(minor), int(patch or 0), {"beta": 0, "rc": 1, None: 2}[stage], int(number or 0))


def release_build_number(version):
    key = version_key(version)
    if key[3] == 2:
        return 999
    if not 1 <= key[4] <= 499:
        raise ValueError("Prerelease number must be 1..499")
    return key[4] + (499 if key[3] == 1 else 0)


def validate_release_code(code, version, previous, tag):
    # A failed 2.4.2 publication may already have updated its old-client bridge.
    resuming_bridge = (tag == "v2.4.1" and version == "2.4.2" and
                       previous.get("versionName") == version and code == previous["versionCode"])
    if code <= previous["versionCode"] and not resuming_bridge:
        raise ValueError("Increase VERSION_CODE: APK code must exceed " + str(previous["versionCode"]) + " from " + tag)


def provider_release_plan(version, index, commit_sha, published_releases, min_version_code=0):
    """
    Computes a distinct Provider Edition tag (`provider-v<version>-<shortsha>`) and strictly monotonic
    Android `versionCode` across repeated provider releases on the same upstream version and across
    upstream upgrades.

    Returns dict(tag, name, build, version_code, already_released).
    """
    key = version_key(version)
    short_sha = commit_sha.strip()[:7]
    if not re.fullmatch(r"[0-9a-fA-F]{7}", short_sha):
        raise ValueError("Invalid commit SHA: " + str(commit_sha))
    stage = {0: "beta", 1: "rc"}.get(key[3])
    base_ver = f"{key[0]}.{key[1]}.{key[2]}" + (f"-{stage}.{key[4]}" if stage else "")
    tag = f"{PROVIDER_TAG_PREFIX}{base_ver}-{short_sha}"
    name = f"Rawline Provider Edition {base_ver} ({short_sha})"

    max_code = 0
    for release in published_releases:
        if release.get("draft"):
            continue
        rtag = release.get("tag_name", "")
        if not rtag.startswith(PROVIDER_TAG_PREFIX):
            continue
        target_sha = (release.get("target_commitish") or "").strip()
        manifest = release.get("_manifest")
        if manifest is None:
            manifest = embedded_manifest(release.get("body") or "")
        manifest_sha = (manifest or {}).get("sourceCommitSha", "").strip()
        if rtag == tag or (commit_sha and (target_sha == commit_sha or manifest_sha == commit_sha)):
            return {
                "tag": rtag,
                "name": name,
                "build": ((manifest or {}).get("versionCode", index * 1000 + 1)) % 1000,
                "version_code": (manifest or {}).get("versionCode", index * 1000 + 1),
                "already_released": True,
            }
        prev_code = int((manifest or {}).get("versionCode") or 0)
        if prev_code > max_code:
            max_code = prev_code

    base_code = index * 1000
    floor_code = int(min_version_code or 0)
    next_code = max(base_code + 1, max_code + 1, floor_code)
    build = next_code - base_code
    if not 1 <= build <= 999:
        raise ValueError(
            f"Increase VERSION_CODE in nb4a.properties: next provider build ({next_code}) exceeds range for VERSION_CODE={index}"
        )
    return {
        "tag": tag,
        "name": name,
        "build": build,
        "version_code": next_code,
        "already_released": False,
    }


def fetch_github_releases(repo, token):
    req = urllib.request.Request(
        f"https://api.github.com/repos/{repo}/releases?per_page=100",
        headers={"Authorization": "Bearer " + token, "User-Agent": "Rawline-release"},
    )
    with urllib.request.urlopen(req, timeout=30) as response:
        releases = json.load(response)
    for release in releases:
        if release.get("draft"):
            continue
        previous = embedded_manifest(release.get("body") or "")
        asset = next((a for a in release.get("assets", []) if a["name"] == "rawline-update.json"), None)
        if previous is None and asset:
            with urllib.request.urlopen(asset["browser_download_url"], timeout=30) as resp:
                previous = json.load(resp)
        release["_manifest"] = previous
    return releases


if __name__ == "__main__":
    props = Path("nb4a.properties").read_text().splitlines()
    version = next(line.split("=", 1)[1].strip() for line in props if line.startswith("VERSION_NAME="))
    index = int(next(line.split("=", 1)[1] for line in props if line.startswith("VERSION_CODE=")))
    namespace = os.environ.get("RELEASE_NAMESPACE", "provider").strip().lower()

    if namespace == "provider":
        commit_sha = os.environ.get("TARGET_SHA") or subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
        releases = []
        if os.environ.get("GH_TOKEN") and os.environ.get("GITHUB_REPOSITORY"):
            releases = fetch_github_releases(os.environ["GITHUB_REPOSITORY"], os.environ["GH_TOKEN"])
        min_code = int((os.environ.get("MIN_PROVIDER_VERSION_CODE") or "0").strip() or "0")
        plan = provider_release_plan(version, index, commit_sha, releases, min_version_code=min_code)
        if plan["already_released"] and os.environ.get("PUBLISH") == "true":
            raise SystemExit(f"Commit {commit_sha[:10]} is already published as {plan['tag']}; refusing duplicate release")
        with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
            output.write(f"tag={plan['tag']}\nname={plan['name']}\nbuild={plan['build']}\nversion_code={plan['version_code']}\n")
    else:
        key = version_key(version)
        build = release_build_number(version)
        code = index * 1000 + build
        stage = {0: "beta", 1: "rc"}.get(key[3])
        tag = f"rawline-{key[0]}.{key[1]}.{key[2]}" + (f"-{stage}{'.' if key[4] < 10 else ''}{key[4]}" if stage else "")
        if os.environ.get("PUBLISH") == "true":
            releases = fetch_github_releases(os.environ["GITHUB_REPOSITORY"], os.environ["GH_TOKEN"])
            for release in releases:
                if release["draft"] or not release["tag_name"].startswith("rawline-"):
                    continue
                if key <= version_key(release["tag_name"]):
                    raise SystemExit("Increase VERSION_NAME above published release " + release["tag_name"])
                previous = release.get("_manifest")
                if previous is not None:
                    validate_release_code(code, version, previous, release["tag_name"])
        with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
            output.write(f"tag={tag}\nname={version}\nbuild={build}\nversion_code={code}\n")
