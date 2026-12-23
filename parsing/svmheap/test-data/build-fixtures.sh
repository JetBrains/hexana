#!/usr/bin/env bash
# Builds the native image fixtures of :parsing:svmheap. See README.md next to this script.
#
#   build-fixtures.sh [ce-21] [ce-25] [oracle-25]   build in Docker; default: ce-21 ce-25
#   GRAALVM_HOME=<jdk> build-fixtures.sh <name>     build with a local native-image instead
#
# Writes <name>.elf.gz, <name>.histogram.txt and <name>.version.txt next to this script. The full image and the build log go to
# ../build/native-image-fixtures/<name>/ and are not committed. An oracle-25 or local build stays in that directory only.
set -euo pipefail

MAX_FIXTURE_BYTES=$((3 * 1024 * 1024))

fail() {
  echo "error: $*" >&2
  exit 1
}

# HeapHistogram of GraalVM 21 and 25 writes through a PrintWriter(System.out) that it never flushes, so the end of each section
# is lost. Compiles that release's own HeapHistogram, with a flush after each row, into <out>/patch to replace the builder's
# class. The class runs in the builder only and is not part of the image. Releases without the defect are left alone.
patch_histogram() {
  local out=$1 home=${GRAALVM_HOME:-${JAVA_HOME:-}}
  local class=com/oracle/svm/hosted/image/HeapHistogram
  local builder=$home/lib/svm/builder source=$out/patch-src/$class.java code

  [ -f "$builder/svm.src.zip" ] || return 0
  mkdir -p "$out/patch-src"
  (cd "$out/patch-src" && "$home/bin/jar" xf "$builder/svm.src.zip" "$class.java")
  [ -f "$source" ] || return 0
  code=$(< "$source")
  [[ $code == *'new PrintWriter(System.out)'* ]] || return 0
  # The dropped assertions only check that the option is set; compiling them would need the Graal compiler module.
  sed -e '/^ *assert /d' -e 's/out\.format(entryFormat.*;$/& out.flush();/' "$source" > "$source.patched"
  [[ $(< "$source.patched") == *'out.flush();'* ]] || fail "cannot add the flush to $class.java"
  mv "$source.patched" "$source"
  "$home/bin/javac" -nowarn -proc:none -implicit:none -cp "$builder/*" --add-modules jdk.internal.vm.ci \
    --add-exports jdk.internal.vm.ci/jdk.vm.ci.meta=ALL-UNNAMED -d "$out/patch" "$source"
}

# The rows of the total section must add up to the "Total; count; size" line of the summary, which GraalVM prints directly.
check_histogram() {
  local histogram=$1 log=$2 expected actual
  expected=$(awk -F '; ' '$1 == "Total" { print $2, $3 }' "$log")
  actual=$(awk '$1 ~ /^[0-9]+$/ && $2 ~ /^[0-9]+$/ { count += $1; size += $2 } END { printf "%.0f %.0f", count, size }' "$histogram")
  [ -n "$expected" ] || fail "no 'Total; count; size' summary line in $log"
  [ "$actual" = "$expected" ] || fail "incomplete histogram $histogram: rows give '$actual', the build says '$expected' (count size)"
}

# Runs inside the container, or directly with GRAALVM_HOME. Arguments: source file, output directory.
build_image() {
  local source=$1 out=$2 bin=""
  if [ -n "${GRAALVM_HOME:-}" ]; then bin="$GRAALVM_HOME/bin/"; fi

  rm -rf "$out/classes" "$out/patch" "$out/patch-src"
  mkdir -p "$out/classes"
  "${bin}javac" -d "$out/classes" "$source"
  "${bin}native-image" --version > "$out/version.txt"
  uname -sm >> "$out/version.txt"
  patch_histogram "$out"
  local patch=()
  if [ -d "$out/patch" ]; then patch=("-J--patch-module=org.graalvm.nativeimage.builder=$out/patch"); fi
  "${bin}native-image" ${patch[@]+"${patch[@]}"} --no-fallback --gc=serial \
    -H:+UnlockExperimentalVMOptions -H:+PrintHeapHistogram \
    --initialize-at-build-time=HeapFixture,HeapMarker \
    -cp "$out/classes" -o "$out/heap-fixture" HeapFixture > "$out/build.log" 2>&1 \
    || { cat "$out/build.log" >&2; fail "native-image failed"; }

  # Only the total section: the sections before it repeat types per heap partition.
  awk '/=== Total ===/ { total = 1; print; next } /^[[:space:]]*===/ { total = 0 } total' "$out/build.log" > "$out/histogram.txt"
  [ -s "$out/histogram.txt" ] || fail "no '=== Total ===' histogram section in $out/build.log"
  check_histogram "$out/histogram.txt" "$out/build.log"

  if [ "$(head -c 4 "$out/heap-fixture" | od -An -tx1 | tr -d ' \n')" != 7f454c46 ]; then
    echo "not an ELF image, no slimmed fixture is written"
    return
  fi
  slim_image "$out"
}

# Keeps the image heap and the section that holds the VM identity string.
slim_image() {
  local out=$1 section identity=""
  while read -r section; do
    rm -f "$out/section.bin"
    objcopy -O binary --only-section="$section" "$out/heap-fixture" "$out/section.bin" 2> /dev/null || continue
    if [ -s "$out/section.bin" ] && grep -aq 'com\.oracle\.svm\.core\.VM=' "$out/section.bin"; then
      identity=$section
      break
    fi
  done < <(objdump -h "$out/heap-fixture" | awk '$1 ~ /^[0-9]+$/ { print $2 }')
  rm -f "$out/section.bin"
  [ -n "$identity" ] || fail "no section holds the VM identity string"
  echo "VM identity string: $identity" >> "$out/version.txt"

  objcopy --only-section=.svm_heap --only-section="$identity" "$out/heap-fixture" "$out/heap-fixture.slim"
  gzip -n -9 -c "$out/heap-fixture.slim" > "$out/heap-fixture.slim.gz"
}

if [ "${1:-}" = --inside ]; then
  build_image "$2" "$3"
  exit
fi

SCRIPT_DIR=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
WORK_DIR=$(dirname -- "$SCRIPT_DIR")/build/native-image-fixtures
CE_REPOSITORY=ghcr.io/graalvm/native-image-community
# patch_histogram changes the directory, so a relative path must be resolved first.
if [ -n "${GRAALVM_HOME:-}" ]; then GRAALVM_HOME=$(cd -- "$GRAALVM_HOME" && pwd); fi

[ $# -gt 0 ] || set -- ce-21 ce-25
for name in "$@"; do
  # Pinned by digest (from <name>.version.txt); the tags move.
  case $name in
    ce-21) image=${CE_21_IMAGE:-$CE_REPOSITORY@sha256:faed0fd6809b138254bdd6c7046e56894f4d9566ecbc7b0952aab43e65e16e0e} ;;
    ce-25) image=${CE_25_IMAGE:-$CE_REPOSITORY@sha256:0d936f32bb8acb5bc60c41b33e05f064d7a6aaf36b726538296c54949bd4a3c0} ;;
    oracle-25) image=${ORACLE_25_IMAGE:-container-registry.oracle.com/graalvm/native-image:25} ;;
    *) fail "unknown fixture $name" ;;
  esac
  out=$WORK_DIR/$name
  rm -rf "$out"
  mkdir -p "$out"

  if [ -n "${GRAALVM_HOME:-}" ]; then
    build_image "$SCRIPT_DIR/src/HeapFixture.java" "$out"
    echo "image: local native-image" >> "$out/version.txt"
  else
    docker run --rm --entrypoint bash --user "$(id -u):$(id -g)" -e HOME=/tmp \
      -v "$SCRIPT_DIR:/fixture:ro" -v "$out:/out" \
      "$image" /fixture/build-fixtures.sh --inside /fixture/src/HeapFixture.java /out
    echo "image: $(docker image inspect --format '{{join .RepoDigests " "}}' "$image")" >> "$out/version.txt"
  fi

  if [ "$name" = oracle-25 ] || [ -n "${GRAALVM_HOME:-}" ]; then
    echo "$name: not for the repository, use HEXANA_NATIVE_IMAGE=$out/heap-fixture"
    continue
  fi
  bytes=$(wc -c < "$out/heap-fixture.slim.gz" | tr -d ' ')
  [ "$bytes" -le "$MAX_FIXTURE_BYTES" ] || fail "$name: slimmed image is $bytes bytes, the limit is $MAX_FIXTURE_BYTES"
  cp "$out/heap-fixture.slim.gz" "$SCRIPT_DIR/$name.elf.gz"
  cp "$out/histogram.txt" "$SCRIPT_DIR/$name.histogram.txt"
  cp "$out/version.txt" "$SCRIPT_DIR/$name.version.txt"
  echo "$name: $bytes bytes, full image in $out/heap-fixture"
done
