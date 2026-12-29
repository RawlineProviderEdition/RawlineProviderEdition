"""Validate signed APKs and publish them atomically as a GitHub release."""
from concurrent.futures import ThreadPoolExecutor
import json
import os
import subprocess
from pathlib import Path
from tempfile import TemporaryDirectory
from release_assets import embedded_manifest, expected_targets, release_notes, sha256


def gh(*args, check=True):
    return subprocess.run(["gh", *args], check=check, capture_output=True, text=True)


def validate_assets(dist, manifest):
    if manifest["packageName"] != "app.rawline.mobile" or manifest["channel"] != "stable":
        raise ValueError("Unexpected release package or channel")
    if set(manifest["assets"]) != set(expected_targets()):
        raise ValueError("Missing APK architecture")
    names = {entry["name"] for entry in manifest["assets"].values()}
    if names != {p.name for p in dist.glob("*.apk")}:
        raise ValueError("Release APKs differ from verified metadata")
    for entry in manifest["assets"].values():
        name = entry["name"]
        if Path(name).name != name or "/" in name or "\\" in name or not name.endswith(".apk"):
            raise ValueError("Unsafe APK name")
        if name.endswith("-unsigned.apk"):
            raise ValueError("Refusing to publish unsigned APK: " + name)
        apk = dist / name
        if apk.stat().st_size != entry["size"] or sha256(apk) != entry["sha256"]:
            raise ValueError("APK changed after verification: " + name)
    return sorted(dist / name for name in names)


def validate_bridge(previous, manifest):
    for key in ("packageName", "signerSha256"):
        if previous[key] != manifest[key]:
            raise ValueError("Legacy update would change " + key)
    if previous["versionCode"] > manifest["versionCode"]:
        raise ValueError("Legacy update would downgrade the APK")
    if previous["versionCode"] == manifest["versionCode"] and previous != manifest:
        raise ValueError("Different APKs have the same versionCode")


def format_provider_notes(base_notes, manifest, tag):
    if not tag.startswith("provider-v"):
        return base_notes
    lines = [
        base_notes.rstrip(),
        "",
        "## Provider Edition Verification Metadata",
        f"- **Version**: `{manifest['versionName']}` (versionCode `{manifest['versionCode']}`)",
    ]
    if manifest.get("sourceCommitSha"):
        lines.append(f"- **Source Commit**: `{manifest['sourceCommitSha']}`")
    if manifest.get("upstreamStableSha"):
        lines.append(f"- **Upstream Stable Base**: `{manifest['upstreamStableSha']}`")
    lines.append(f"- **Signing Certificate SHA-256**: `{manifest['signerSha256']}`")
    lines.append("")
    lines.append("### Verified Per-ABI APKs (`SHA-256`)")
    for abi in expected_targets():
        entry = manifest["assets"][abi]
        lines.append(f"- `{abi}`: `{entry['name']}` (`{entry['sha256']}`)")
    return "\n".join(lines) + "\n"


def upload_apks_parallel(tag, apks):
    if len(apks) <= 1:
        if apks:
            gh("release", "upload", tag, *apks, "--clobber")
        return
    with ThreadPoolExecutor(max_workers=len(apks)) as pool:
        futures = [pool.submit(gh, "release", "upload", tag, apk, "--clobber") for apk in apks]
        for future in futures:
            future.result()


def _release_publish_flags(tag):
    return ["--prerelease", "--latest=false"] if "-beta" in tag or "-rc" in tag else ["--latest"]


def stage_draft(dist, notes, tag, target, title):
    """Validate verified APKs, create/update a draft GitHub Release, and upload APKs in parallel."""
    manifest = json.loads((dist / "rawline-update.json").read_text(encoding="utf-8"))
    apks = validate_assets(dist, manifest)
    enriched_notes = format_provider_notes(notes, manifest, tag)
    with TemporaryDirectory(prefix="rawline-release-") as directory:
        directory = Path(directory)
        body = directory / "notes.md"
        with body.open("w", encoding="utf-8", newline="\n") as fh:
            fh.write(release_notes(enriched_notes, manifest))
        # Old updaters resolve APKs inside the release that holds their JSON.
        # shortcut: old clients scan 20 releases; retain this bridge while migrating them.
        bridge = manifest["versionName"] == "2.4.2"
        if bridge:
            gh("release", "download", "v2.4.1", "--pattern", "rawline-update.json", "--dir", directory)
            previous = json.loads((directory / "rawline-update.json").read_text(encoding="utf-8"))
            validate_bridge(previous, manifest)

        existing = gh("release", "view", tag, "--json", "isDraft,targetCommitish", check=False)
        if existing.returncode == 0:
            draft = json.loads(existing.stdout)
            if not draft["isDraft"] or draft["targetCommitish"] != target:
                raise ValueError("Refusing to overwrite an existing release")
            gh("release", "edit", tag, "--title", title, "--notes-file", body)
        elif "release not found" in existing.stderr.lower() or "404" in existing.stderr:
            gh("release", "create", tag, "--draft", "--target", target, "--title", title, "--notes-file", body)
        else:
            raise RuntimeError(existing.stderr)

        upload_apks_parallel(tag, apks)

        if bridge:
            # Publish the manifest last: clients must never see metadata before its APKs exist.
            upload_apks_parallel("v2.4.1", apks)
            gh("release", "upload", "v2.4.1", dist / "rawline-update.json", "--clobber")


def finalize_draft(tag, target, title):
    """Verify staged draft assets match the embedded manifest and flip draft=false."""
    existing = gh("release", "view", tag, "--json", "isDraft,targetCommitish,body,assets")
    draft = json.loads(existing.stdout)
    if not draft.get("isDraft") or draft.get("targetCommitish") != target:
        raise ValueError("Refusing to publish non-draft or mismatched-commit release")
    manifest = embedded_manifest(draft.get("body") or "")
    if manifest is None:
        raise ValueError("Draft release is missing embedded update metadata")
    if manifest["packageName"] != "app.rawline.mobile" or manifest["channel"] != "stable":
        raise ValueError("Unexpected release package or channel")
    if set(manifest["assets"]) != set(expected_targets()):
        raise ValueError("Draft release is missing an expected APK architecture")
    expected_assets = {entry["name"]: entry["size"] for entry in manifest["assets"].values()}
    for name in expected_assets:
        if not name.endswith(".apk") or name.endswith("-unsigned.apk"):
            raise ValueError("Refusing to publish invalid or unsigned APK: " + name)
    actual_assets = {asset["name"]: asset["size"] for asset in draft.get("assets", [])}
    if actual_assets != expected_assets:
        raise ValueError(f"Draft release assets {actual_assets} differ from verified manifest {expected_assets}")
    gh("release", "edit", tag, "--title", title, "--draft=false", *_release_publish_flags(tag))


def cleanup_draft(tag, target):
    """Delete a staged draft for this exact commit if downstream verification jobs failed."""
    existing = gh("release", "view", tag, "--json", "isDraft,targetCommitish", check=False)
    if existing.returncode != 0:
        return
    draft = json.loads(existing.stdout)
    if draft.get("isDraft") and draft.get("targetCommitish") == target:
        gh("release", "delete", tag, "--yes")


def publish(dist, notes, tag, target, title):
    stage_draft(dist, notes, tag, target, title)
    # Single-step publish preserves full edit with --notes-file for callers not splitting draft/finalize.
    manifest = json.loads((dist / "rawline-update.json").read_text(encoding="utf-8"))
    enriched_notes = format_provider_notes(notes, manifest, tag)
    with TemporaryDirectory(prefix="rawline-release-") as directory:
        body = Path(directory) / "notes.md"
        with body.open("w", encoding="utf-8", newline="\n") as fh:
            fh.write(release_notes(enriched_notes, manifest))
        gh("release", "edit", tag, "--title", title, "--notes-file", body, "--draft=false", *_release_publish_flags(tag))


if __name__ == "__main__":
    mode = os.environ.get("PUBLISH_MODE", "publish").strip().lower()
    if mode == "stage-draft":
        stage_draft(Path("dist"), Path("RELEASE_NOTES.md").read_text(encoding="utf-8"),
                    os.environ["TAG"], os.environ["TARGET"], os.environ["RELEASE_NAME"])
    elif mode == "finalize":
        finalize_draft(os.environ["TAG"], os.environ["TARGET"], os.environ["RELEASE_NAME"])
    elif mode == "cleanup-draft":
        cleanup_draft(os.environ["TAG"], os.environ["TARGET"])
    elif mode == "publish":
        publish(Path("dist"), Path("RELEASE_NOTES.md").read_text(encoding="utf-8"),
                os.environ["TAG"], os.environ["TARGET"], os.environ["RELEASE_NAME"])
    else:
        raise SystemExit(f"Unsupported PUBLISH_MODE: {mode}")
