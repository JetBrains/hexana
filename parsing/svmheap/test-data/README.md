# Native image fixtures

Small images built by real GraalVM releases, used by `NativeImageFixtureTest`.

**Status.** Both fixtures are built and pass their tests. Bytes that belong to no object: 0.6% of the section in `ce-21` (48032 of
7852032), 6.6% in `ce-25` (507640 of 7667712).

| Fixture | Container image (the script pins it by digest) |
|---|---|
| `ce-21` | `ghcr.io/graalvm/native-image-community:21` |
| `ce-25` | `ghcr.io/graalvm/native-image-community:25` |

`oracle-25` (`container-registry.oracle.com/graalvm/native-image:25`) can be built for a local check. It is not committed, because it is
not clear that the Oracle licence allows redistributing part of a built image.

## Files per fixture

- `<name>.elf.gz`: the image reduced to `.svm_heap` and the section with the VM identity string.
- `<name>.histogram.txt`: the `=== Total ===` section of `-H:+PrintHeapHistogram`, printed by the same build.
- `<name>.version.txt`: `native-image --version`, platform, identity section and container image digest.
- `<name>.layout.txt`: the measured layout, written by hand from the reader output (step 3).

## Truncated histograms in GraalVM 21 and 25

`HeapHistogram` prints through a `PrintWriter(System.out)` that is never flushed, so every section loses its end. The script takes
`HeapHistogram.java` from the release's own `lib/svm/builder/svm.src.zip`, adds a flush and loads it into the image builder with
`--patch-module`. The class is not part of the image. For every build the script checks that the rows add up to the
`Total; count; size` line of the summary, and fails if they do not.

## Regenerating

1. Run `bash parsing/svmheap/test-data/build-fixtures.sh` from the repository root. It needs Docker and network access. The limit is 3 MB
   per fixture and 8 MB in total; the script checks the first one. Full images stay in `parsing/svmheap/build/native-image-fixtures/`.
2. To move to a newer image, take its digest from `<name>.version.txt` and put it into the script. Tags move.
3. Read the full image, and copy the nine `name=value` layout lines into `<name>.layout.txt`:

   ```bash
   HEXANA_NATIVE_IMAGE="$PWD/parsing/svmheap/build/native-image-fixtures/ce-21/heap-fixture" \
     ./gradlew :parsing:svmheap:jvmTest --tests '*NativeImageReaderTest*' --rerun --info
   ```

   Record the layout only after `matches build histogram` passes. The histogram is independent evidence, the layout file is not.
4. Repeat with the unpacked `<name>.elf.gz`. Layout, totals and `typesHash` must be the same as for the full image. Record the result here.

With `GRAALVM_HOME` set, the script uses that JDK instead of Docker. The result stays in `parsing/svmheap/build/native-image-fixtures/` and
never replaces a committed fixture. Use it for a check through `HEXANA_NATIVE_IMAGE`.

| Fixture | Full and slimmed image give the same result |
|---|---|
| `ce-21` | yes: same layout, 97352 objects, 913 types, `typesHash=1532194309` |
| `ce-25` | yes: same layout, 88411 objects, 963 types, `typesHash=1209895259` |

## Licence

`src/HeapFixture.java` belongs to this repository. The images also contain objects of the GraalVM Community Edition class library and
runtime, which are under GPL-2.0 with the Classpath Exception.
