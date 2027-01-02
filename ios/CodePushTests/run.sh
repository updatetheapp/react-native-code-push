#!/bin/bash
# Compiles the library for the Mac, with stubs for React Native and UIKit, and runs the tests.
# No simulator is needed.
#
#   ios/CodePushTests/run.sh          all tests
#   ios/CodePushTests/run.sh <name>   one test
#
# CODEPUSH_SOURCES=<folder> tests another copy of ios/CodePush, for example that of an older commit.
set -euo pipefail
tests="$(cd "$(dirname "$0")" && pwd)"
sources="${CODEPUSH_SOURCES:-$tests/../CodePush}"
# In the temporary folder of the user. Only the folder of this run is removed at the end.
work="$(mktemp -d)"
# Updates that were signed before 9.1.0. The Java tests use the same folder.
export CODEPUSH_SIGNED_BEFORE="$tests/../../android/app/src/test/resources/signed-before-9.1.0"
trap 'rm -rf "$work"' EXIT
id="codepush.tests.$$"

mkdir -p "$work/include" "$work/objects"
find "$sources" -mindepth 2 -name '*.h' -exec cp {} "$work/include/" \;

export SDKROOT="$(xcrun --sdk macosx --show-sdk-path)" tests sources work
compile() {
  clang -c -fobjc-arc -w -g -DHAVE_INTTYPES_H -DHAVE_STDINT_H -DHAVE_ZLIB -DZLIB_COMPAT -DHAVE_WZAES -DHAVE_PKCRYPT \
    -I"$tests/stubs" -I"$sources" -I"$work/include" "$1" -o "$work/objects/$(basename "$1").o"
}
export -f compile
find "$sources" "$tests" \( -name '*.m' -o -name '*.c' \) -print0 | xargs -0 -n 1 -P 4 bash -c 'compile "$0"'
clang "$work"/objects/*.o -framework Foundation -framework Security -lz -liconv -o "$work/program"

# Every test is an app of its own, because the library keeps the state of a launch in static variables
# and in the user defaults. So the tests can also run at the same time.
run() {
  local app="$work/$1.app/Contents"
  mkdir -p "$app/MacOS" "$app/Resources"
  cp "$work/program" "$app/MacOS/Tests"
  echo 'binary' > "$app/Resources/main.jsbundle"
  cat > "$app/Info.plist" <<X
<?xml version="1.0" encoding="UTF-8"?>
<plist version="1.0"><dict>
<key>CFBundleIdentifier</key><string>$id.$1</string>
<key>CFBundleExecutable</key><string>Tests</string>
<key>CFBundleShortVersionString</key><string>1.0.0</string>
</dict></plist>
X
  local result=0 output
  output="$(CODEPUSH_TEST_DIR="$work/$1" "$app/MacOS/Tests" "$1" 2>&1)" || result=1
  defaults delete "$id.$1" > /dev/null 2>&1 || true
  # "defaults delete" can leave an empty file. An empty name stops here, so only the file of this test is removed.
  rm -f "${HOME:?}/Library/Preferences/${id:?}.${1:?}.plist"
  if [ $result = 0 ]; then
    echo "ok    $1"
  else
    printf 'FAIL  %s\n%s\n' "$1" "$(echo "$output" | sed 's/^/      /')"
  fi
  return $result
}
export -f run
export id
# A list that fails or is empty must not pass as a run without failures.
names="${1:-$("$work/program" --list)}"
[ -n "$names" ] || { echo "No test ran"; exit 1; }
echo "$names" | xargs -n 1 -P 4 bash -c 'run "$0"'
echo "$(echo "$names" | wc -l | tr -d ' ') tests passed"
