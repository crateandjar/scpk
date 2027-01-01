import json
import subprocess
import unittest
from datetime import datetime, timezone
from unittest.mock import Mock, call, patch

import prune_ci_caches as prune


NOW = datetime(2027, 1, 8, tzinfo=timezone.utc)
MAIN = "refs/heads/main"


def cache(i, key, ref=MAIN):
    timestamp = f"2027-01-01T00:00:{i:02d}Z"
    return dict(id=i, ref=ref, key=key, size_in_bytes=1, created_at=timestamp, last_accessed_at=timestamp)


def rust(i, role="test"):
    return f"linux-arm64-mbx-scpk-{role}-v2-target-rust-0123456789ab-deps-{i:016x}-inc"


class Cleanup(unittest.TestCase):
    def expired(self, entries, closed=None):
        return {c["id"] for c in prune.candidates(entries, closed, NOW)}

    def test_only_closed_merge_refs(self):
        entries = [
            cache(1, "any", "refs/pull/42/merge"),
            cache(2, "other", "refs/pull/42/merge"),
            cache(3, "any", "refs/pull/43/merge"),
            cache(4, "any", "refs/pull/42/head"),
            cache(5, "any", "refs/heads/feature"),
            cache(6, "any"),
        ]
        closed = Mock(side_effect=lambda n: n == "42")
        self.assertEqual(self.expired(entries, closed), {1, 2})
        self.assertEqual(closed.call_args_list, [call("42"), call("43")])

    def test_fixtures_by_shard_and_aot_by_recency(self):
        entries = [cache(i, f"test-cache-v3-Linux-ARM64-1-{i:064x}") for i in (1, 3, 2)]
        entries[0]["last_accessed_at"] = NOW.isoformat()
        entries += [cache(4, f"test-cache-v3-Linux-ARM64-2-{1:064x}")]
        entries += [cache(i, f"aot-Linux-ARM64-{1:064x}-{i:064x}") for i in (5, 6, 7)]
        self.assertEqual(self.expired(entries), {2, 5})

    def test_mise_by_tool_set(self):
        entries = [
            cache(1, "scpk-mise-rust-linux-arm64-old"),
            cache(2, "scpk-mise-rust-linux-arm64-new"),
            cache(3, "scpk-mise-jvm-linux-arm64-old"),
            cache(4, "scpk-mise-docs-linux-arm64-old"),
            cache(5, "scpk-mise-rust-linux-x64-old"),
        ]
        self.assertEqual(self.expired(entries), {1})

    def test_rust_keeps_paired_metadata_and_latest_incremental_per_target(self):
        entries = [cache(i, rust(i)) for i in (1, 2, 3)]
        entries += [
            cache(4, rust(1) + "-source-times"),
            cache(5, rust(2) + "-source-times"),
            cache(6, rust(1, "lint")),
            cache(7, rust(3) + "-unknown"),
        ]
        entries += [cache(i, rust(2) + f"-incremental-{i:040x}") for i in (8, 9, 10)]
        entries += [cache(11, rust(3) + f"-incremental-{11:040x}")]
        self.assertEqual(self.expired(entries), {1, 4, 8, 9})

    def test_in_flight_rust_upload(self):
        entry = cache(1, rust(1) + "-source-times")
        entry["created_at"] = NOW.isoformat()
        self.assertEqual(self.expired([entry]), set())

    @patch("prune_ci_caches.api")
    def test_all_pages_and_preview_by_default(self, api):
        pages = [{"actions_caches": [cache(i, rust(i))]} for i in (1, 3, 2)]
        api.return_value = json.dumps(pages)
        with patch("sys.argv", ["prune"]), patch("builtins.print"):
            prune.main()
        self.assertEqual(api.call_count, 1)
        with patch("sys.argv", ["prune", "--apply"]), patch("builtins.print"):
            prune.main()
        api.assert_called_with("--include", "--method", "DELETE", f"{prune.REPO}/actions/caches/1")

    @patch("prune_ci_caches.api")
    def test_evicted_cache_is_excluded_from_totals(self, api):
        entries = [cache(i, rust(i)) for i in range(5)]
        api.side_effect = [
            json.dumps([{"actions_caches": entries}]),
            subprocess.CalledProcessError(1, "gh", output="HTTP/2.0 404 Not Found"),
            "",
            "",
        ]
        with patch("sys.argv", ["prune", "--apply"]), patch("builtins.print") as output:
            prune.main()
        output.assert_called_with("Deleted 2 caches (2 bytes)")

    @patch("prune_ci_caches.api")
    def test_only_ignores_a_missing_cache_on_delete(self, api):
        api.side_effect = [
            subprocess.CalledProcessError(1, "gh", output="HTTP/2.0 404 Not Found"),
            subprocess.CalledProcessError(1, "gh", output="HTTP/2.0 403 Forbidden"),
        ]
        with patch("builtins.print"):
            prune.delete_cache(1)
        with self.assertRaises(subprocess.CalledProcessError):
            prune.delete_cache(2)

    @patch("prune_ci_caches.api")
    def test_failed_pr_lookup_aborts_before_any_delete(self, api):
        entries = [cache(i, "any", f"refs/pull/{i}/merge") for i in (1, 2)]
        api.side_effect = [
            json.dumps([{"actions_caches": entries}]),
            "closed",
            subprocess.CalledProcessError(1, "gh"),
        ]
        with patch("sys.argv", ["prune", "--apply"]), self.assertRaises(subprocess.CalledProcessError):
            prune.main()
        self.assertNotIn("DELETE", str(api.call_args_list))
