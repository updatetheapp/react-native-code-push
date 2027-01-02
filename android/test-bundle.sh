#!/bin/bash
# Checks that codepush.gradle never gives a release build without the newest JavaScript bundle. It stops before the
# native code, so it takes about a minute. run-tests.sh calls it.
#
# Usage: android/test-bundle.sh <folder of a React Native app that has this library>
set -euo pipefail
cd "$1"
apply='apply from: "../../node_modules/react-native-code-push/android/codepush.gradle"'
grep -qF "$apply" android/app/build.gradle || printf '\n%s\n' "$apply" >> android/app/build.gradle
printf '\nconsole.log(require("./bundle-test.json").text);\n' >> index.js

build="$PWD/android/app/build"
made="$build/generated/assets/react/release"
merged="$build/intermediates/assets/release/mergeReleaseAssets"
log="$(mktemp)"
trap 'rm -f "$log"' EXIT

fail() { echo "FAILED: $1"; tail -40 "$log"; exit 1; }
gradle() { (cd android && ./gradlew --no-daemon --no-build-cache "$@") > "$log" 2>&1; }
check_assets() {
    gradle :app:mergeReleaseAssets || fail "$1: the build failed"
    [ -s "$merged/CodePushHash" ] || fail "$1: no CodePushHash"
    grep -aq "$2" "$merged/index.android.bundle" || fail "$1: the newest bundle is missing"
    echo "ok: $1"
}

echo '{"text": "bundle-test-one"}' > bundle-test.json
check_assets "first build" bundle-test-one

# Gradle can miss a file that is deleted outside of a task. Then it skips the bundle task.
gradle :app:help || fail "the configuration failed"
[ -f "$made/index.android.bundle" ] || fail "the configuration of the build deleted the bundle"
echo "ok: the configuration deletes nothing"

# The same output folder again: here the merge failed with "Duplicate resources".
check_assets "second build" bundle-test-one

# Gradle does not see a change in a JSON file.
echo '{"text": "bundle-test-two"}' > bundle-test.json
check_assets "build after a change in a JSON file" bundle-test-two

rm "$made/index.android.bundle"
if gradle :app:mergeReleaseAssets -x :app:createBundleReleaseJsAndAssets; then fail "a build without a bundle succeeded"; fi
grep -q "CodePush: the JavaScript bundle .* is missing" "$log" || fail "a build without a bundle failed for another reason"
echo "ok: a build without a bundle fails"
