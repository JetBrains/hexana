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
