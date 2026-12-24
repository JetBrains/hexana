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

## Damage detection

An array with a too large length covers the objects after it, and the walk does not count them. The reader reports
`svmheap.reference_inside_object` if a reference points inside an object. Elements of object arrays are references. A slot (one offset in
all objects of one hub) holds references if at least 95% of its distinct non-null values point to an object start. One value inside an
object is therefore only reported next to at least 19 that point to a start.

### Detected damage

Each row is 2000 random arrays with one changed length each, fixed seeds. Changes that alignment hides are drawn again. "Wrong counts" are
reads that succeed with wrong counts without the check.

| Damage | `ce-21` caught / wrong counts | `ce-25` caught / wrong counts |
|---|---|---|
| Length + 1 element | 1915 / 1999 (95.8%) | 1900 / 1992 (95.4%) |
| Longer by 1 to 24 bytes, at least one element | 1981 / 2000 (99.1%) | 1956 / 1995 (98.0%) |
| Longer by 25 to 4096 bytes, at least one element | 1984 / 2000 (99.2%) | 1963 / 1981 (99.1%) |
| One flipped bit in the length | 1012 / 1814 (55.8%) | 1005 / 1750 (57.4%) |
| Shorter | 24 / 2000 (1.2%) | 2 / 1999 (0.1%) |

The rest of each 2000 fails with another code. Shortened arrays leave bytes without an owner and rarely cause a reference into an object. A
flipped bit makes many lengths shorter.

Why "length + 1 element" was missed, counted once by a separate probe on the same arrays:

| Reason | `ce-21` | `ce-25` |
|---|---|---|
| Only slots with fewer than 20 distinct targets refer to the covered object | 60 | 51 |
| Nothing refers to the covered object | 22 | 36 |
| The array covers only bytes without an owner | 2 | 4 |
| Other | 0 | 1 |

### Remaining risk: a valid image could be rejected

Slots with other data, such as function pointers, can hold values that look like references. If such a slot mostly points to object starts
by chance, and at least once inside an object, the reader rejects a valid image. The message names the type and the offset of the slot.

- **Real images.** The rule judged 103 valid images and rejected none: Linux arm64 and amd64 and macOS arm64, 4-byte and 8-byte references,
  built by GraalVM 17 to 25. For 12 of them the limit for bytes without an owner had to be lifted first, because the reader rejects them
  with `svmheap.walk_incomplete`. This check used a limit of 90%. A slot that passes 95% also passes 90%, so 95% cannot reject more
  images. The 91 images that need no lifted limit were read again with 95%, and all are accepted.
- **Other address layouts.** Each image fixes one distance between code and heap. A probe adds the same random multiple of 8 to every value
  in all slots that are not 100% exact, 20,000 times per image, and counts how often the rule rejects the image. Share of rejected shifts,
  average / worst image, for shifts in both directions:

  | Images | up to 1 MiB | up to the section size |
  |---|---|---|
  | 37 ELF | 0.06% / 0.9% | 0.4% / 1.9% |
  | 62 Mach-O | 0.15% / 1.9% | 0.6% / 2.7% |

  The 4 other ELF images, which were built for this check, are not in this table or the next one.

  The worst ELF images at 1 MiB are from GraalVM CE 25 for amd64 and have 8-byte references. The worst Mach-O images have 4-byte
  references. The risk is not tied to one reference size.
- **Not checked.** PE images, images with G1, and a comparison with a build histogram on amd64.

The shares compare rules. They are not probabilities for real images.

### Why the limit is 95%

A higher limit rejects fewer valid images and misses more damage. "Shift" is the share of rejected shifts of up to 1 MiB on the 37 ELF
and the 62 Mach-O images, average / worst image.

| Limit | Length + 1 element caught, `ce-21` / `ce-25` | Shift, ELF | Shift, Mach-O |
|---|---|---|---|
| 90% | 97.1% / 96.0% | 0.39% / 7.1% | 0.28% / 3.0% |
| **95% (used)** | **95.8% / 95.4%** | **0.06% / 0.9%** | **0.15% / 1.9%** |
| 99% | 89.0% / 88.8% | 0.003% / 0.08% | 0.004% / 0.2% |

The limit applies to distinct values because function pointers repeat. The next table shows the shift probe on the two fixtures with other
rules, for shifts in the given range, where "section" is the section size (about 7.5 MiB). Each cell is `ce-21` / `ce-25`, the number of
rejections out of 20,000. A limit of 95% implies a minimum of 19 exact values.

| Rule (minimum exact, minimum share) | ±64 KiB | ±1 MiB | ± section |
|---|---|---|---|
| Words 10, 90% | 34 / 15 | 709 / 178 | 1028 / 721 |
| Distinct 10, 50% | 0 / 0 | 1468 / 1093 | 1585 / 1602 |
| Distinct 10, 75% | 0 / 0 | 0 / 736 | 3 / 267 |
| Distinct 5, 90% | 0 / 0 | 0 / 0 | 0 / 2 |
| Distinct 10, 90% | 0 / 0 | 0 / 0 | 0 / 2 |
| Distinct 20, 90% | 0 / 0 | 0 / 0 | 0 / 2 |
| **Distinct, 95% (used)** | **0 / 0** | **0 / 0** | **0 / 1** |

### Why not every word that points inside an object is an error

Valid images have thousands of words that only look like such references. Measured once by a separate probe:

| Source of the word | `ce-21` | `ce-25` |
|---|---|---|
| Vtable tail of `java.lang.Class` hubs | 13612 | 14946 |
| Fields of instances (method and function pointers, packed ints) | 1261 | 1234 |
| Primitive arrays, including `CFunctionPointer[]` | 528 | 526 |
| Fixed fields of hubs | 13 | 34 |
| Bytes outside objects | 5 | 2 |
| Elements of object arrays | 0 | 0 |

### Read time

Median of 101 reads after 20 warm-up reads, one thread. Each number is the median of three runs, with and without the check in turn.
Darwin 27.2.0 on aarch64, OpenJDK 21.0.7. Other programs were running on the machine. Three earlier pairs were discarded
because the load was too high.

| Fixture | Without the check | With the check | Difference |
|---|---|---|---|
| `ce-21` | 32.6 ms | 40.3 ms | +7.7 ms (24%) |
| `ce-25` | 21.4 ms | 26.7 ms | +5.3 ms (25%) |

### Measuring again

```bash
HEXANA_HEAP_DAMAGE=1 ./gradlew :parsing:svmheap:jvmTest --tests '*HeapDamageTest*' --rerun --info
HEXANA_HEAP_DAMAGE=1 ./gradlew :parsing:svmheap:jvmTest --tests '*HeapReadTimeTest*' --rerun --info
```

The probes are not part of the tests.

## Licences

This section records what the files contain and where the licence texts come from. It is not a legal assessment. The texts are in
[`licenses/`](licenses/), unchanged, retrieved from the release tags below on 2026-12-23.

`src/HeapFixture.java`, the script and the layout files belong to this repository. The other files are derived from GraalVM builds:

| File | SHA-256 |
|---|---|
| `ce-21.elf.gz` | `89f6be8cf4ef7ac3f2f6482e57883c3530f036ac9a601758517ce91ea31a900d` |
| `ce-21.histogram.txt` | `3130d51a282244a4ca1e7718b5afb0709b9d8f7ecab612d0309569a98bfb1beb` |
| `ce-25.elf.gz` | `89f9fc3c89f4b2956df9ff7a850268ef5913527c578df7eea0a72266a8e78c97` |
| `ce-25.histogram.txt` | `17895cbc73f7f3ea590f82cf5735ea2a7f0d752f93dcbc26592c644c7d79aae8` |

### Upstream sources

`<name>.version.txt` records the release of each build. The JDK of GraalVM CE is Labs OpenJDK, which is OpenJDK with JVMCI changes; its
version is in `common.json` of the GraalVM tag.

| Fixture | Source | Tag | Commit |
|---|---|---|---|
| `ce-21` | GraalVM CE | [`jdk-21.0.2`][graal-21] | `ae4900070c090467b487e02c766784632ad72a10` |
| `ce-21` | Labs OpenJDK | [`jvmci-23.1-b30`][labs-21] | `ab2d4a908153c2a7cffd89e74764c181ad8bb087` |
| `ce-21` | OpenJDK | [`jdk-21.0.2+13`][openjdk-21] | `375769c6986866210a0f36aad580e3ac8e9eb068` |
| `ce-25` | GraalVM CE | [`jdk-25.0.2`][graal-25] | `981ecb6e1be6bf4591a6dd24b48ea053221209f5` |
| `ce-25` | Labs OpenJDK | [`25.0.2+10-jvmci-b01`][labs-25] | `2ea5f0bb564c9bf42ce06a65d96fb7941ebfd6d2` |
| `ce-25` | OpenJDK | [`jdk-25.0.2+10`][openjdk-25] | `405a5699ebd097464ed3fc9345414b0774a2edc9` |

[graal-21]: https://github.com/oracle/graal/tree/jdk-21.0.2
[labs-21]: https://github.com/graalvm/labs-openjdk-21/tree/jvmci-23.1-b30
[openjdk-21]: https://github.com/openjdk/jdk21u/tree/jdk-21.0.2+13
[graal-25]: https://github.com/oracle/graal/tree/jdk-25.0.2
[labs-25]: https://github.com/graalvm/labs-openjdk/tree/25.0.2+10-jvmci-b01
[openjdk-25]: https://github.com/openjdk/jdk25u/tree/jdk-25.0.2+10

### What the images contain

- Objects and type names of the GraalVM runtime (`com.oracle.svm.*`, `jdk.graal.compiler.*` or `org.graalvm.compiler.*`) and of the JDK
  class library, including the currency tables of `java.util.Currency`, the word boundary tables of `sun.text.RuleBasedBreakIterator` and
  the root and English locale data in `sun.util.resources` and `sun.text.resources`. Both projects are published under GPL-2.0 with the
  Classpath Exception.
- Objects of `org.graalvm.collections` and `org.graalvm.nativeimage`, which are part of the GraalVM SDK and under UPL-1.0.
- Data that OpenJDK takes from Unicode, so three of its third-party notices are included:
  - `icu.md`: nearly all of the normalization data `nfc.nrm` and `nfkc.nrm` is in both images, in `ce-25` with swapped byte order.
  - `unicode.md`: the character property tables of `java.lang.CharacterData*`, generated from the Unicode Character Database, and the
    complete character name file `java/lang/uniName.dat`, zlib-compressed.
  - `cldr.md`: the locale list and time zone identifiers of `sun.util.cldr`, and the root and English CLDR locale data: names of languages,
    scripts, regions, currencies, time zones and months, and date patterns.

  The locale data of the JDK and of CLDR is gzip-compressed, in `byte[]` objects that belong to
  `com.oracle.svm.core.jdk.localization.bundles.CompressedBundle`. A plain text search of the image does not find it.
- Time zone rules from the IANA database, whose source files say that they are in the public domain.
- `.data`: the VM identity strings, option names and error messages of the runtime.

The other notices in `java.base` (AES, ASM, libutl, Public Suffix List, SipHash, zlib) are not included: the histograms list no type of
those components. Names of packages such as ASM, JLine and Xerces do occur, as strings in the module and package tables.

### Licence texts

| File in `licenses/` | Upstream file |
|---|---|
| `GraalVM-CE-21.0.2-LICENSE.txt` | <https://github.com/oracle/graal/blob/jdk-21.0.2/LICENSE> |
| `GraalVM-CE-25.0.2-LICENSE.txt` | <https://github.com/oracle/graal/blob/jdk-25.0.2/LICENSE> |
| `GraalVM-SDK-21.0.2-UPL-1.0-LICENSE.md` | <https://github.com/oracle/graal/blob/jdk-21.0.2/sdk/LICENSE.md> |
| `GraalVM-SDK-25.0.2-UPL-1.0-LICENSE.md` | <https://github.com/oracle/graal/blob/jdk-25.0.2/sdk/LICENSE.md> |
| `OpenJDK-LICENSE.txt` | <https://github.com/openjdk/jdk21u/blob/jdk-21.0.2+13/LICENSE> |
| `OpenJDK-21.0.2-cldr.md` | <https://github.com/openjdk/jdk21u/blob/jdk-21.0.2+13/src/java.base/share/legal/cldr.md> |
| `OpenJDK-21.0.2-icu.md` | <https://github.com/openjdk/jdk21u/blob/jdk-21.0.2+13/src/java.base/share/legal/icu.md> |
| `OpenJDK-21.0.2-unicode.md` | <https://github.com/openjdk/jdk21u/blob/jdk-21.0.2+13/src/java.base/share/legal/unicode.md> |
| `OpenJDK-25.0.2-cldr.md` | <https://github.com/openjdk/jdk25u/blob/jdk-25.0.2+10/src/java.base/share/legal/cldr.md> |
| `OpenJDK-25.0.2-icu.md` | <https://github.com/openjdk/jdk25u/blob/jdk-25.0.2+10/src/java.base/share/legal/icu.md> |
| `OpenJDK-25.0.2-unicode.md` | <https://github.com/openjdk/jdk25u/blob/jdk-25.0.2+10/src/java.base/share/legal/unicode.md> |

`OpenJDK-LICENSE.txt` is byte-identical in both OpenJDK tags and both Labs OpenJDK tags. The two GraalVM CE texts differ only in the
copyright years and one space in the title.
