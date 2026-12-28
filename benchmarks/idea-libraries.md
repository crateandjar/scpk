# IntelliJ dependency refresh in multi-module workspaces

## Live editor check

IntelliJ IDEA 2026.3.2 on macOS, Scala plugin 2026.3.845, Scala 3.9.0 and project JDK 27.

1. Generate a workspace with `scpk ide idea`. Give `app` a `workspace:*` dependency on `util` and leave `isolated` independent. Open the workspace in IDEA and keep it open for the rest of the test.
2. Request basic completion on `import cats.Funct` in `app`. IDEA reported no suggestions.
3. Add `org.typelevel::cats-core: 2.13.0` to `util` and run `scpk install`. Only `util.iml` and `app.iml` changed under `.idea`. Both modules offered Cats completions and resolved `cats.Functor` to 2.13.0. Opening the declaration from `app` showed `Functor.scala` from the attached sources. The same prefix in `isolated` returned no suggestions.
4. Switch to 2.12.0, install again and check the declaration in each consumer. Both resolved to 2.12.0. Remove the dependency and install again. Both reported that the declaration could no longer be found.

The live addition scanned 4,540 files across four roots (Cats Core and Kernel classes and sources). The version change scanned 4,121 files across two class roots. Both versions were already indexed locally, so the refresh needed no fresh content indexing.

## Cold indexing and memory

Compare the shared project libraries from `71d8800` with inline module libraries. Generate 40 independent modules with one Scala object each and the same dependencies in every module. Use `modules: ['modules/*']` and `toolchain: { scala: 3.9.0 }` in the workspace file.

```yaml
name: bench01
dependencies:
  org.typelevel::cats-core: 2.13.0
  org.typelevel::cats-effect: 3.5.1
testDependencies:
  org.scalameta::munit: 1.2.1
```

Both lockfiles matched. The two layouts had identical classpaths, order, scopes and source attachments across 520 module-to-JAR references. Each used the same cached 13 class JARs and 12 source JARs. Both kept one shared Scala SDK.

Run IDEA's headless `warmup --project-dir=<path>` on fresh copies with separate empty system and log directories, the same JDK table, Scala plugin and 4 GiB heap. Use a fresh JVM for each run. Cold refers to IDEA's indexes. The OS file cache was left intact.

- Compare per-root records in `log/indexing-diagnostic`. Count the main project scan and the indexing pass that loads file content. Exclude the separate eight-file IDE startup scan when present.
- After IDEA reports that dumb mode has completed, run `jcmd <pid> GC.class_histogram` before it closes the project. Use the live object byte total after full GC. Measure maximum resident set size separately with macOS `/usr/bin/time -l`.
- For generated file size, sum logical file lengths from `.scpk/idea-out/generated` before opening the project.

### Results

Every run produced the same per-root counts. IDEA scanned each of the 25 library roots once, covering 12,003 files and scheduling 11,999 for indexing. The main scan across the entire project and JDK covered 56,398 files, with 55,936 indexed from content. The 40 copies of each library definition did not multiply indexing work.

| Metric | Project libraries | Inline libraries |
| --- | ---: | ---: |
| Generated XML | 125,109 B | 347,994 B |
| Library entities including SDK | 14 | 521 |
| Library root objects | 25 | 1,000 |
| Median live heap across all runs | 456.6 MiB | 458.8 MiB |
| Median peak resident memory across all runs | 2,970 MiB | 2,926 MiB |

The extra definitions cost 218 KiB of XML. Median live heap rose by 2.2 MiB (about 0.5%). This is a whole-JVM measurement. The extra library objects account for part of that difference. Peak resident memory varied by hundreds of MiB, so the observed difference in peak memory is inconclusive.

Each batch used four fresh processes per layout. The first batch overlapped other work, including a Cargo build during the first inline run. The repeat used the opposite launch order with no concurrent builds. Times below are medians of each run's main scan plus content indexing, using IDEA's `totalWallTimeWithPauses` for both phases.

| Batch | Shared time | Inline time | Shared live heap | Inline live heap |
| --- | ---: | ---: | ---: | ---: |
| Initial | 18.47 s | 21.50 s | 456.6 MiB | 458.9 MiB |
| Repeat | 17.19 s | 16.62 s | 456.4 MiB | 458.6 MiB |

The repeat ranged from 15.59 to 17.73 s for shared libraries and 16.30 to 18.11 s for inline libraries. The timing difference changed direction across batches. These runs establish equal file counts and a small increase in live heap on this fixture. They do not establish a speed advantage or predict costs for much larger dependency graphs.
