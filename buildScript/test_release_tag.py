import unittest
from release_tag import (
    has_release_relevant_changes,
    previous_provider_release_sha,
    provider_release_plan,
    release_build_number,
    validate_release_code,
)


class ReleaseCodeTest(unittest.TestCase):
    def test_resuming_the_transition_does_not_allow_other_equal_or_lower_codes(self):
        previous = dict(versionName="2.4.2", versionCode=69999)
        validate_release_code(69999, "2.4.2", previous, "v2.4.1")
        validate_release_code(70999, "2.4.3", previous, "v2.4.2")
        for code, version, tag in ((68999, "2.4.2", "v2.4.1"), (69999, "2.4.2", "v2.4.2"), (69999, "2.4.3", "v2.4.1")):
            with self.assertRaises(ValueError):
                validate_release_code(code, version, previous, tag)

    def test_prereleases_and_stable_increase(self):
        versions = ["1.4.2-beta.1", "1.4.2-beta.2", "1.4.2-beta.10", "1.4.2-rc.1", "1.4.2"]
        codes = [release_build_number(v) for v in versions]
        self.assertEqual(codes, [1, 2, 10, 500, 999])
        self.assertEqual(codes, sorted(set(codes)))

    def test_beta3_exceeds_legacy_beta_codes(self):
        self.assertGreater(36 * 1000 + release_build_number("1.4.2-beta.3"), 35999)

    def test_out_of_range_is_rejected(self):
        with self.assertRaises(ValueError):
            release_build_number("1.4.2-beta.500")

    def test_provider_release_plan_tags_monotonic_codes_and_idempotency(self):
        first = provider_release_plan("1.1.6", 112, "abcdef1234567890", [])
        self.assertEqual(first["tag"], "provider-v1.1.6-abcdef1")
        self.assertEqual(first["build"], 1)
        self.assertEqual(first["version_code"], 112001)
        self.assertFalse(first["already_released"])

        existing = [
            {
                "draft": False,
                "tag_name": "provider-v1.1.6-abcdef1",
                "target_commitish": "abcdef1234567890",
                "_manifest": {"versionCode": 112001, "sourceCommitSha": "abcdef1234567890"},
            }
        ]
        # Same commit SHA is detected as already released (no duplicate release).
        dup = provider_release_plan("1.1.6", 112, "abcdef1234567890", existing)
        self.assertTrue(dup["already_released"])

        # Second provider release on same upstream 1.1.6 increments versionCode monotonically.
        second = provider_release_plan("1.1.6", 112, "1234567abcdef000", existing)
        self.assertEqual(second["tag"], "provider-v1.1.6-1234567")
        self.assertEqual(second["build"], 2)
        self.assertEqual(second["version_code"], 112002)

        # Next upstream release 1.1.7 (VERSION_CODE=113) continues monotonically.
        next_up = provider_release_plan("1.1.7", 113, "9999999abcdef000", existing)
        self.assertEqual(next_up["tag"], "provider-v1.1.7-9999999")
        self.assertEqual(next_up["version_code"], 113001)

        # Optional min_version_code preserves monotonic upgrades after a fresh repo recreation.
        floored = provider_release_plan("1.1.7", 113, "8888888abcdef000", [], min_version_code=113004)
        self.assertEqual(floored["version_code"], 113004)
        self.assertEqual(floored["build"], 4)

    def test_documentation_and_housekeeping_changes_do_not_trigger_release(self):
        docs_only = [
            "AGENTS.md",
            "HANDOFF.md",
            "docs/APK_SIGNING.md",
            "app/src/main/README.MD",
            ".gitignore",
            "LICENSE",
            ".github/pull_request_template.md",
        ]
        self.assertFalse(has_release_relevant_changes(docs_only))
        self.assertFalse(has_release_relevant_changes([]))
        for path in (
            "app/src/main/java/App.kt",
            "nb4a.properties",
            ".github/workflows/release.yml",
            ".github/actions/android-build/action.yml",
            "buildScript/release_tag.py",
            "snapshot.png",
        ):
            self.assertTrue(has_release_relevant_changes(["AGENTS.md", path]), path)

    def test_previous_provider_release_sha_uses_newest_provider_manifest(self):
        releases = [
            {"tag_name": "rawline-1.2.6", "draft": False, "_manifest": {"sourceCommitSha": "upstream"}},
            {"tag_name": "provider-v1.2.6-bbbbbbb", "draft": False, "_manifest": {"sourceCommitSha": "latest"}},
            {"tag_name": "provider-v1.2.5-aaaaaaa", "draft": False, "_manifest": {"sourceCommitSha": "old"}},
        ]
        self.assertEqual(previous_provider_release_sha(releases), "latest")
        self.assertEqual(previous_provider_release_sha(releases[:1]), "")


if __name__ == "__main__":
    unittest.main()
