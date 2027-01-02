#!/usr/bin/env bash
set -uo pipefail
#
# Regression guard for issue #1821: a Native test binary must still relink after CI has dropped the
# module's Scala Native work directory.
#
# Usage:
#   native-relink-selftest.sh [module]
#   native-relink-selftest.sh --self-test
#
# [module]  cross-project base name, default kyo-data (the cheapest module with a Native test binary).
#
# What it proves, in three steps against the real build:
#
#   1. CI=1 <module>Native/Test/nativeLink succeeds, and the `native-settings` hook leaves the work
#      directory holding nothing but `build-checksum`.
#   2. The mtime of one .nir on the module's classpath is bumped. That is the whole trigger: Scala
#      Native's build-skip checksum covers classpath mtimes, so the next link rebuilds, while every
#      compilation unit's NIR is byte-identical so incremental codegen considers all of them unchanged.
#   3. The relink succeeds and emits no missing-object diagnostics. On Linux, both binaries
#      declare a non-executable GNU_STACK segment.
#
# Step 3 is what regressed. When the hook deleted `<workdir>/generated` but left `package2hash`, the
# incremental-codegen state naming those IR files, codegen skipped regenerating every unchanged unit
# and handed clang object paths for files nobody had written. Codegen and compilation both logged
# success; the link died on `clang: error: no such file or directory: .../<hash>.ll.o`.
#
# Reads SBT_CMD (the sbt binary, default `sbt`) from the environment; mutates nothing outside the
# module's own target directory, and touches no tracked file.

MISSING_OBJECT_RE='no such file or directory.*\.ll\.o'

# -- self-test mode (must precede argument handling) --
# Exercises this harness against a faked sbt and a faked module target tree, so each case asserts the
# verdict this script reaches for a known build outcome rather than just its own exit code: the happy
# path, a failing first link, the #1821 relink failure, a hook that stopped pruning, a relink that was
# skipped rather than rebuilt, and a missing .nir.
if [ "${1:-}" = "--self-test" ]; then
    # Absolute: the fixture symlinks this script into a temp directory, and a relative target would
    # dangle there.
    SELF="$(cd "$(dirname "$0")" && pwd)/$(basename "$0")"
    PASS=0; FAIL=0; TOTAL=0
    SELFDIR=$(mktemp -d)
    trap 'rm -rf "$SELFDIR"' EXIT

    WORKDIR_REL="target/out/native0.5/scala-3.x/kyo-data/native-test"
    CLASSES_REL="target/out/native0.5/scala-3.x/kyo-data/classes"

    # Build a fake repo whose layout matches what the real script discovers, plus a stub sbt whose
    # behaviour per invocation is read from a scenario file. The stub emulates the build AND the
    # `native-settings` hook, so a case can model the hook regressing as well as the link failing.
    make_fixture() {
        rm -rf "$SELFDIR/repo"
        mkdir -p "$SELFDIR/repo/scripts" "$SELFDIR/repo/$CLASSES_REL/kyo" "$SELFDIR/repo/$WORKDIR_REL"
        ln -s "$SELF" "$SELFDIR/repo/scripts/native-relink-selftest.sh"
        ln -s "$(dirname "$SELF")/sbt-heap-lib.sh" "$SELFDIR/repo/scripts/sbt-heap-lib.sh"
        : > "$SELFDIR/repo/$CLASSES_REL/kyo/Sample.nir"
        : > "$SELFDIR/repo/$WORKDIR_REL/build-checksum"
        : > "$SELFDIR/repo/calls.log"
        echo Darwin > "$SELFDIR/repo/os"
        echo rw > "$SELFDIR/repo/stack-mode"
        cat > "$SELFDIR/uname" <<STUB
#!/usr/bin/env bash
cat "$SELFDIR/repo/os"
STUB
        cat > "$SELFDIR/readelf" <<STUB
#!/usr/bin/env bash
[ "\$1" = -lW ] && [ -f "\$2" ] || exit 2
n=\$(( \$(cat "$SELFDIR/repo/reads" 2>/dev/null || echo 0) + 1 ))
echo "\$n" > "$SELFDIR/repo/reads"
mode=\$(cat "$SELFDIR/repo/stack-mode")
case "\$mode" in
    error) exit 3 ;;
    missing) echo '  LOAD 0 0 0 0 0 R E 0x1000' ;;
    rwe) echo '  GNU_STACK 0 0 0 0 0 RWE 0x10' ;;
    rw-then-rwe)
        if [ "\$n" = 1 ]; then flags=RW; else flags=RWE; fi
        echo "  GNU_STACK 0 0 0 0 0 \$flags 0x10" ;;
    rw) echo '  GNU_STACK 0 0 0 0 0 RW 0x10' ;;
esac
STUB
        chmod +x "$SELFDIR/uname" "$SELFDIR/readelf"
    }

    # <exit-1> <exit-2> <mode>
    #   mode=clean      both links rebuild and prune
    #   mode=stale      relink prints the #1821 missing-object errors
    #   mode=unpruned   links succeed but the hook leaves the work directory populated
    #   mode=skipped    relink short-circuits instead of rebuilding
    # Generated shell variables expand when the stub runs, not while writing it.
    # shellcheck disable=SC2016
    make_sbt_stub() {
        {
            printf '#!/usr/bin/env bash\n'
            printf 'n=$(( $(cat "%s/n" 2>/dev/null || echo 0) + 1 )); echo "$n" > "%s/n"\n' "$SELFDIR" "$SELFDIR"
            printf 'printf "%%s\\n" "$*" >> "%s/repo/calls.log"\n' "$SELFDIR"
            printf 'wd="%s/repo/%s"\n' "$SELFDIR" "$WORKDIR_REL"
            printf 'if [ "$n" = 1 ]; then code=%s; else code=%s; fi\n' "$1" "$2"
            printf 'mode=%s\n' "$3"
            printf 'if [ "$n" = 2 ] && [ "$mode" = skipped ]; then\n'
            printf '  echo "[info] Build skipped: No changes detected in build configuration and class path contents since last build."\n'
            printf '  exit "$code"\n'
            printf 'fi\n'
            printf 'echo "[info] Produced 141 LLVM IR files"\n'
            printf 'if [ "$n" = 2 ] && [ "$mode" = stale ]; then\n'
            printf '  echo "[error] clang: error: no such file or directory: $wd/generated/373c1303.ll.o"\n'
            printf 'fi\n'
            printf 'mkdir -p "$wd/generated"; : > "$wd/generated/373c1303.ll"; : > "$wd/build-checksum"\n'
            printf ': > "${wd%%/native-test}/kyo-data-test"\n'
            printf 'if [ "$mode" != unpruned ]; then rm -rf "$wd/generated"; fi\n'
            printf 'exit "$code"\n'
        } > "$SELFDIR/sbt"
        chmod +x "$SELFDIR/sbt"
    }

    # Run the real script against the fixture. Sets NR_EXIT.
    run_harness() {
        rm -f "$SELFDIR/n"
        ( cd "$SELFDIR/repo" && PATH="$SELFDIR:$PATH" "$SELFDIR/repo/scripts/native-relink-selftest.sh" kyo-data ) \
            >"$SELFDIR/out.log" 2>&1
        NR_EXIT=$?
    }

    exit_is()    { [ "$NR_EXIT" = "$1" ]; }
    links_run()  { [ "$(wc -l < "$SELFDIR/repo/calls.log" | tr -d ' ')" = "$1" ]; }
    out_has()    { grep -qF -- "$1" "$SELFDIR/out.log"; }

    record() {
        TOTAL=$((TOTAL+1))
        if [ "$1" = "ok" ]; then echo "  PASS: $2"; PASS=$((PASS+1))
        else echo "  FAIL: $2"; FAIL=$((FAIL+1)); fi
    }

    echo "Running native-relink-selftest.sh self-tests..."

    # 1. Both links rebuild, prune, and stay clean.
    make_fixture; make_sbt_stub 0 0 clean; run_harness
    if exit_is 0 && links_run 2; then record ok "clean relink after the intermediates drop passes"
    else record no "clean relink after the intermediates drop passes"; fi

    # 1b. Both links start sbt with the link role's heap, as ci-test.sh's link batches do.
    link_heap=$(. "$(dirname "$SELF")/sbt-heap-lib.sh" 2>/dev/null; sbt_heap link)
    if [ -n "$link_heap" ] && [ "$(grep -cxF -- "--server $link_heap kyo-dataNative/Test/nativeLink" "$SELFDIR/repo/calls.log")" = 2 ]
    then record ok "both links run with the link role's heap"
    else record no "both links run with the link role's heap"; fi

    # 2. A failing first link aborts before the relink.
    make_fixture; make_sbt_stub 1 0 clean; run_harness
    if exit_is 1 && links_run 1; then record ok "first link failure aborts before the relink"
    else record no "first link failure aborts before the relink"; fi

    # 3. The #1821 regression: relink reports missing .ll.o objects.
    make_fixture; make_sbt_stub 0 1 stale; run_harness
    if exit_is 1 && out_has "1821"; then record ok "relink on missing .ll.o objects fails and cites #1821"
    else record no "relink on missing .ll.o objects fails and cites #1821"; fi

    # 3b. Same missing objects, but the link process still exits 0: the log alone must condemn it.
    make_fixture; make_sbt_stub 0 0 stale; run_harness
    if exit_is 1 && out_has "1821"; then record ok "missing .ll.o in the log fails even on a zero exit"
    else record no "missing .ll.o in the log fails even on a zero exit"; fi

    # 4. A hook that stopped pruning is a regression of the disk fix, not of the link.
    make_fixture; make_sbt_stub 0 0 unpruned; run_harness
    if exit_is 1 && out_has "not pruned"; then record ok "an unpruned work directory fails"
    else record no "an unpruned work directory fails"; fi

    # 5. A relink that short-circuits proves nothing, so it must not pass.
    make_fixture; make_sbt_stub 0 0 skipped; run_harness
    if exit_is 1 && out_has "did not rebuild"; then record ok "a skipped relink fails as vacuous"
    else record no "a skipped relink fails as vacuous"; fi

    # 6. No exported jar and no .nir on the classpath is a setup error, distinct from a build failure.
    make_fixture; make_sbt_stub 0 0 clean; rm -f "$SELFDIR/repo/$CLASSES_REL/kyo/Sample.nir"; run_harness
    if exit_is 2 && links_run 1; then record ok "a classpath with no jar or .nir exits 2"
    else record no "a classpath with no jar or .nir exits 2"; fi

    # 6b. Under sbt 2 exportJars, the exported jar is touched instead of classes/*.nir (skipping publish jars).
    make_fixture; make_sbt_stub 0 0 clean
    rm -f "$SELFDIR/repo/$CLASSES_REL/kyo/Sample.nir"
    : > "$SELFDIR/repo/target/out/native0.5/scala-3.x/kyo-data/kyo-data_native0.5_3-1.0.0-SNAPSHOT.jar"
    : > "$SELFDIR/repo/target/out/native0.5/scala-3.x/kyo-data/kyo-data_native0.5_3-sources.jar"
    : > "$SELFDIR/repo/target/out/native0.5/scala-3.x/kyo-data/kyo-data_native0.5_3.jar"
    run_harness
    if exit_is 0 && links_run 2 && out_has "kyo-data_native0.5_3.jar"; then
        record ok "sbt 2 exported jar invalidates build-checksum without loose .nir files"
    else record no "sbt 2 exported jar invalidates build-checksum without loose .nir files"; fi

    # Linux must inspect the ELF stack after both real links; Darwin skips this check.
    make_fixture; make_sbt_stub 0 0 clean; echo Linux > "$SELFDIR/repo/os"; run_harness
    if exit_is 0 && links_run 2 && [ "$(cat "$SELFDIR/repo/reads" 2>/dev/null)" = 2 ]; then
        record ok "Linux checks a non-executable stack after both links"
    else record no "Linux checks a non-executable stack after both links"; fi

    for mode in rwe missing error; do
        make_fixture; make_sbt_stub 0 0 clean; echo Linux > "$SELFDIR/repo/os"
        echo "$mode" > "$SELFDIR/repo/stack-mode"; run_harness
        if exit_is 1 && links_run 1 && out_has "stack"; then record ok "Linux rejects stack inspection: $mode"
        else record no "Linux rejects stack inspection: $mode"; fi
    done

    make_fixture; make_sbt_stub 0 0 clean; echo Linux > "$SELFDIR/repo/os"
    echo rw-then-rwe > "$SELFDIR/repo/stack-mode"; run_harness
    if exit_is 1 && links_run 2 && out_has "stack"; then record ok "Linux rejects an executable stack introduced by relinking"
    else record no "Linux rejects an executable stack introduced by relinking"; fi

    # Negative control: a deliberately wrong expectation MUST flip FAIL, proving the harness is not
    # vacuous. Not counted in the scenario total.
    make_fixture; make_sbt_stub 0 0 clean; run_harness
    if exit_is 1; then echo "  SELFTEST-BUG: negative control passed"; FAIL=$((FAIL+1)); fi

    echo ""
    echo "Results: $PASS/$TOTAL passed, $FAIL failed"
    [ "$FAIL" -eq 0 ] && [ "$TOTAL" -eq 14 ]
    exit $?
fi

MODULE="${1:-kyo-data}"
PROJECT="${MODULE}Native"
SBT_CMD="${SBT_CMD:-sbt}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
LOG=$(mktemp)
trap 'rm -f "$LOG"' EXIT

. "$ROOT/scripts/sbt-heap-lib.sh"
HEAP=$(sbt_heap link) || exit 2

log()  { echo "=== [native-relink] $* ==="; }
fail() { echo "=== [native-relink] FAILED: $* ===" >&2; exit "${2:-1}"; }

# The single sbt invocation shape under test. CI=1 is what arms the `native-settings` drop hook, which
# reads the environment rather than a setting.
link() {
    log "$1: CI=1 $SBT_CMD --server $HEAP $PROJECT/Test/nativeLink"
    ( cd "$ROOT" && CI=1 "$SBT_CMD" --server "$HEAP" "$PROJECT/Test/nativeLink" ) 2>&1 | tee "$LOG"
    return "${PIPESTATUS[0]}"
}

# Newest Native output directory for <name>, supporting sbt 2's unified target/out/native*/scala-*/<module>/
# layout as well as sbt 1's <module>/native/target/scala-*/ layout.
resolve() {
    local name="$1" newest="" candidate
    for candidate in \
        "$ROOT"/target/out/native*/scala-*/"$MODULE"/"$name" \
        "$ROOT"/target/out/native*/scala-*/"$PROJECT"/"$name" \
        "$ROOT/$MODULE"/native/target/scala-*/"$name"; do
        [ -e "$candidate" ] || continue
        [ -z "$newest" ] && newest="$candidate"
        [ "$candidate" -nt "$newest" ] && newest="$candidate"
    done
    printf '%s' "$newest"
}

# The hook keeps build-checksum (Scala Native's build-skip state, which needs no other work directory
# file) and drops everything else. Anything left over is either the disk fix regressing or a new state
# file that outlives the IR it describes, which is how #1821 happened.
assert_pruned() {
    local workdir="$1" stage="$2" entry name saved
    local leftovers=()
    saved=$(shopt -p nullglob dotglob)
    shopt -s nullglob dotglob
    for entry in "$workdir"/*; do
        name=$(basename "$entry")
        [ "$name" = "build-checksum" ] && continue
        leftovers+=("$name")
    done
    eval "$saved"
    if [ "${#leftovers[@]}" -gt 0 ]; then
        printf '  %s\n' "${leftovers[@]}" >&2
        fail "$stage: work directory not pruned to build-checksum ($workdir)"
    fi
    log "$stage: work directory pruned to build-checksum"
}

assert_non_executable_stack() {
    [ "$(uname -s)" = Linux ] || return 0
    local stage="$1" binary headers
    binary="$(resolve "${MODULE}-test")"
    [ -n "$binary" ] || fail "$stage: no Native test binary to inspect for stack permissions"
    headers=$(readelf -lW "$binary") || fail "$stage: could not inspect ELF stack permissions"
    if ! printf '%s\n' "$headers" | awk '
        $1 == "GNU_STACK" { count++; if ($7 != "RW") invalid = 1 }
        END { exit (count != 1 || invalid) }
    '; then
        fail "$stage: ELF stack must have one non-executable GNU_STACK segment with RW permissions ($binary)"
    fi
    log "$stage: ELF stack is non-executable"
}

log "module $MODULE"

link "first link" || fail "first link of $PROJECT/Test/nativeLink"

WORKDIR="$(resolve native-test)"
[ -n "$WORKDIR" ] || fail "no native-test work directory under target/out/native*/scala-*/$MODULE or $MODULE/native/target/scala-*"
assert_pruned "$WORKDIR" "first link"
assert_non_executable_stack "first link"

# Find an entry on the module's Native Test classpath whose mtime Scala Native hashes into
# `build-checksum`. Under sbt 2 (`exportJars := true` by default), `Test / fullClasspath` carries
# the exported jar (`<module>_native*_<sv>.jar`) rather than loose `classes/*.nir`; under sbt 1
# (or `exportJars := false`), it carries `classes/*.nir`. Prefer the exported jar when present
# alongside `native-test`, falling back to a `.nir` under `classes/`.
CP_ENTRY=""
OUTDIR="$(dirname "$WORKDIR")"
for jar in "$OUTDIR/${MODULE}"_native*.jar; do
    [ -f "$jar" ] || continue
    suffix="${jar#"$OUTDIR/${MODULE}_native"}"
    case "$suffix" in
        *-*) continue ;;
    esac
    CP_ENTRY="$jar"
    break
done
if [ -z "$CP_ENTRY" ]; then
    CLASSES="$(resolve classes)"
    [ -n "$CLASSES" ] || fail "no classes directory or exported jar under target/out/native*/scala-*/$MODULE or $MODULE/native/target/scala-*" 2
    CP_ENTRY="$(find "$CLASSES" -name '*.nir' -type f 2>/dev/null | head -n1)"
fi
[ -n "$CP_ENTRY" ] || fail "no exported jar or .nir on $MODULE's Native classpath, nothing to invalidate" 2

# Bump one classpath mtime and nothing else. Scala Native's build-skip checksum covers classpath
# mtimes, so this forces a real rebuild; the NIR bytes are untouched, so every compilation unit looks
# unchanged to incremental codegen. That combination is what a CI relink hits and what #1821 broke.
log "invalidating the build-skip checksum: touch ${CP_ENTRY#"$ROOT"/}"
touch "$CP_ENTRY"

link "relink" || fail "relink of $PROJECT/Test/nativeLink after the intermediates drop (see issue #1821)"

if grep -qE "$MISSING_OBJECT_RE" "$LOG"; then
    grep -E "$MISSING_OBJECT_RE" "$LOG" | sed 's/^/  /' >&2
    fail "relink referenced object files that codegen never wrote (see issue #1821)"
fi
if ! grep -q "LLVM IR files" "$LOG"; then
    fail "relink did not rebuild, so it proves nothing: the checksum invalidation stopped working"
fi
assert_pruned "$WORKDIR" "relink"
assert_non_executable_stack "relink"

log "PASSED: $PROJECT relinks cleanly after the CI intermediates drop"
