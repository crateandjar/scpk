# Build decision evidence (#319)

## Collection

The compile planner feeds the same records to its portable v3 fingerprint and to grouped SHA-256 digests. It reads each input once. On a cache hit it skips finalizing the extra digests and skips all metadata I/O. A successful miss replaces one metadata file alongside the original key, scoped to main or test. It contains the key, four group digests (ordinary sources, toolchain, ordered classpath and options), and keyed digests for generated source groups and upstream compiles. Its size grows with the number of upstream tasks and generators. There is no per-source history.

Only a previous file matching the stored successful key can explain a change. Missing, malformed or stale details produce `historyUnavailable` on a changed key. A missing key produces `noFingerprint` even after a failed build. Cleanup removes the matching metadata. Seeding a key without details still permits a hit. A missing classes directory invalidates an otherwise identical compile. No change to the worker protocol or cache key is required.

Generators report the first failing check on the existing stamp. The combined input fingerprint cannot distinguish configuration, commands, environment, tool artifacts, declared inputs and upstream resources. Depfile changes and output tree mismatches are separate checks. Generator execution does not imply changed generated sources. Skipped tasks name unsuccessful prerequisites.

The reporter exposes a `reasons` array of objects with a `kind` and, when applicable, a related `task` on `task.end` events and JSON task summaries. Only task IDs from the current graph and typed causes enter this field. The IDEA Build view follows these links within one invocation. Unknown kinds and older events without evidence are ignored.

## What stays unknown

- The exact edited source, compiler flag, tool or classpath entry inside a changed group.
- Zinc’s internal per-file invalidation decisions. A worker invocation can compile zero files.
- Individual missing class files under an existing classes directory. Resource synchronization happens separately, even on hits.
- Why a historical key is absent or a prior generator stamp is unreadable. Package caches and test selection are outside this preview.

## Cost measurement

Compared the debug CLI at `5c3e4808` and this change on macOS arm64 using the same helper JARs, JDK 25 and warmed checkout. The fixture has 16 Java-only modules with ten empty public classes each. Fifteen modules depend on the first via `workspace:*`. The new binary hit every baseline fingerprint. A source edit in the first module populated all 16 metadata files on the following build.

- Metadata totaled 8,013 bytes (64 KiB allocated on APFS). A 16-hit NDJSON run grew from 1,649 to 2,161 bytes, 32 additional bytes per task. Local task IDs and the number of edges affect these sizes.
- Hyperfine 2.0.0 ran `SCPK_NO_DAEMON=1 scpk -C <fixture> compile --json` without shell startup. Four baseline / candidate / candidate / baseline cycles, four warmups and 15 timed runs per block gave 120 samples per binary. Median wall time was 29.49 ms before and 30.90 ms after (+1.41 ms, 4.8%). The middle 50% spanned 28.24–33.21 ms and 28.54–32.97 ms respectively. Other builds shared the machine, so the small difference sits within observed variability. These timings describe this fixture on debug builds.

This cost supports retaining only the latest group digests. Before adding per-source details, repeat on large, deeply connected workspaces and measure storage growth and release-build latency.
