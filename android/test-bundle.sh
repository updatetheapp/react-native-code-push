#!/bin/bash
# Checks that codepush.gradle never gives a release build without the newest JavaScript bundle. It stops before the
# native code, so it takes a few minutes. run-tests.sh calls it.
#
# Usage: android/test-bundle.sh <folder of a React Native app that has this library>
set -euo pipefail
cd "$1"
library="$PWD/node_modules/react-native-code-push"
apply='apply from: "../../node_modules/react-native-code-push/android/codepush.gradle"'
grep -qF "$apply" android/app/build.gradle || printf '\n%s\n' "$apply" >> android/app/build.gradle
# These settings come after the line that applies codepush.gradle.
cat >> android/app/build.gradle <<'GRADLE'

if (findProperty("bundleTest") == "ownName") { react { bundleAssetName = "own.bundle" } }
if (findProperty("bundleTest") == "writesNothing") { react { cliFile = file("../../writes-nothing.js") } }
if (findProperty("bundleTest") == "taskOff") {
    tasks.matching { it.name == "createBundleReleaseJsAndAssets" }.configureEach { enabled = false }
}
GRADLE
printf '\nconsole.log(require("./bundle-test.json").text);\n' >> index.js
echo 'process.exit(0);' > writes-nothing.js

build="$PWD/android/app/build"
merged="$build/intermediates/assets/release/mergeReleaseAssets"
temp="$(mktemp -d)"
log="$temp/log"
trap 'rm -rf "$temp"' EXIT

fail() { echo "FAILED: $1"; tail -40 "$log"; exit 1; }
gradle() { (cd android && ./gradlew --no-daemon --no-build-cache "$@") > "$log" 2>&1; }
# check_assets <name of the check> <text in the newest JavaScript> <name of the bundle> [Gradle options]
check_assets() {
    local check="$1" text="$2" bundle="$3"; shift 3
    gradle :app:mergeReleaseAssets "$@" || fail "$check: the build failed"
    grep -aq "$text" "$merged/$bundle" || fail "$check: the newest bundle is missing"
    # The folder has another name in older versions of React Native.
    made="$(dirname "$(find "$build/generated/assets" -name CodePushHash)")"
    local resources="${made/generated\/assets/generated/res}"
    node "$library/scripts/generateBundledResourcesHash.js" "$resources" "$merged/$bundle" "$temp" > /dev/null
    cmp -s "$temp/CodePushHash" "$merged/CodePushHash" || fail "$check: CodePushHash does not fit the bundle"
    echo "ok: $check"
}
check_no_bundle() {
    local check="$1"; shift
    if gradle :app:mergeReleaseAssets "$@"; then fail "$check: the build succeeded"; fi
    grep -q "CodePush: the app has no JavaScript bundle" "$log" || fail "$check: the build failed for another reason"
    echo "ok: $check"
}

echo '{"text": "bundle-test-one"}' > bundle-test.json
check_assets "first build" bundle-test-one index.android.bundle

# Gradle can miss a file that is deleted outside of a task. Then it skips the bundle task.
gradle :app:help || fail "the configuration failed"
[ -f "$made/index.android.bundle" ] || fail "the configuration of the build deleted the bundle"
echo "ok: the configuration deletes nothing"

# The same output folder again: here the merge failed with "Duplicate resources".
check_assets "second build" bundle-test-one index.android.bundle

# Gradle does not see a change in a JSON file. Expo writes more files next to the bundle, with a hash in the name.
mkdir -p "$made/www.bundle"
echo 'old' > "$made/www.bundle/old.js"
echo '{"text": "bundle-test-two"}' > bundle-test.json
check_assets "build after a change in a JSON file" bundle-test-two index.android.bundle
[ ! -e "$merged/www.bundle/old.js" ] || fail "a file of the build before is in the assets"
echo "ok: no file of the build before is in the assets"

check_assets "bundleAssetName after the apply line" bundle-test-two own.bundle -PbundleTest=ownName
check_assets "the usual name again" bundle-test-two index.android.bundle

check_no_bundle "a bundle command that writes nothing" -PbundleTest=writesNothing -PhermesEnabled=false

# Now the output folder has no bundle.
check_no_bundle "bundle task off, no bundle" -PbundleTest=taskOff
check_assets "bundle task on again" bundle-test-two index.android.bundle

# Now it has one.
gradle :app:mergeReleaseAssets -PbundleTest=taskOff || fail "bundle task off, old bundle: the build failed"
grep -q "CodePush: the task createBundleReleaseJsAndAssets did not run" "$log" || fail "no warning about an old bundle"
echo "ok: bundle task off, old bundle: a warning"
mkdir -p android/app/src/main/assets
echo 'bundle-test-own' > android/app/src/main/assets/index.android.bundle
gradle :app:mergeReleaseAssets -PbundleTest=taskOff || fail "bundle task off, own bundle: the build failed"
grep -q bundle-test-own "$merged/index.android.bundle" || fail "bundle task off, own bundle: it is not in the assets"
echo "ok: bundle task off, own bundle"
