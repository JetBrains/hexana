# Sourced by the run-*.sh and build.sh scripts. On Windows they run in Git Bash
# (or MSYS2/Cygwin); native tools there need Windows paths, not /c/... ones.

case "${OSTYPE:-}" in
    msys* | cygwin* | win32*) IS_WINDOWS=1 ;;
    *) IS_WINDOWS=0 ;;
esac

# A path as native tools (wasmtime, Chrome, clang) expect it: C:/x/y on
# Windows, unchanged elsewhere.
native_path() {
    if [[ $IS_WINDOWS == 1 ]] && command -v cygpath >/dev/null 2>&1; then
        cygpath -m "$1"
    else
        echo "$1"
    fi
}

# Where throwaway files go. Git Bash's /tmp maps to the Windows temp folder.
temp_dir() {
    local tmp="${TMPDIR:-${TEMP:-/tmp}}"
    echo "${tmp%/}"
}

# "pid N: " for the startup message, so the process can be found in the attach
# list. Under Git Bash, $$ is an MSYS pid, not the Windows one, so it's omitted.
pid_hint() {
    [[ $IS_WINDOWS == 1 ]] || echo "pid $$: "
}
