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
if (findProperty("bundleTest") in ["taskOff", "ownTask"]) {
    tasks.matching { it.name == "createBundleReleaseJsAndAssets" }.configureEach { enabled = false }
}
// Tasks of the app that write into the output folder of the bundle task.
if (findProperty("bundleTest") in ["ownTask", "moreFiles"]) {
    def isOwnTask = findProperty("bundleTest") == "ownTask"
    def output = { tasks.getByName("createBundleReleaseJsAndAssets").jsBundleDir.get().asFile }
    tasks.register("aTaskOfTheApp") {
        doLast {
            output().mkdirs()
            new File(output(), isOwnTask ? "index.android.bundle" : "from-task.txt").text = "bundle-test-app-task"
        }
    }
    tasks.matching { it.name == "createBundleReleaseJsAndAssets" }.configureEach {
        dependsOn("aTaskOfTheApp")
        doFirst { new File(output(), "from-do-first.txt").text = "x" }
    }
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
# The bundle task is off in these builds.
check_task_off() {
    gradle :app:mergeReleaseAssets "-PbundleTest=$2" || fail "$1: the build failed"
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

check_assets "files of the app next to the bundle" bundle-test-two index.android.bundle -PbundleTest=moreFiles
[ -f "$merged/from-task.txt" ] || fail "the file of a task before the bundle task is not in the assets"
[ -f "$merged/from-do-first.txt" ] || fail "the file of a doFirst of the bundle task is not in the assets"
echo "ok: they are in the assets"

check="a bundle command that writes nothing"
if gradle :app:mergeReleaseAssets -PbundleTest=writesNothing -PhermesEnabled=false; then fail "$check: the build succeeded"; fi
grep -q "CodePush: the task createBundleReleaseJsAndAssets ran, but there is no JavaScript bundle" "$log" || fail "$check: the build failed for another reason"
echo "ok: $check"

# The app can have a bundle with another name, or load its JavaScript from Metro. The old bundle must not be in the assets.
check_assets "the next build" bundle-test-two index.android.bundle
check_task_off "bundle task off" taskOff
[ ! -e "$merged/index.android.bundle" ] || fail "bundle task off: the old bundle is in the assets"
grep -q "CodePush: the variant release has no JavaScript bundle" "$log" || fail "bundle task off: no warning"
echo "ok: bundle task off: a warning and no old bundle"

check_assets "bundle task on again" bundle-test-two index.android.bundle
check_task_off "a task of the app makes the bundle" ownTask
grep -q bundle-test-app-task "$merged/index.android.bundle" || fail "a task of the app makes the bundle: it is not in the assets"
echo "ok: a task of the app makes the bundle"

check_assets "bundle task on once more" bundle-test-two index.android.bundle
mkdir -p android/app/src/main/assets
echo 'bundle-test-own' > android/app/src/main/assets/index.android.bundle
check_task_off "own bundle in the assets folder" taskOff
grep -q bundle-test-own "$merged/index.android.bundle" || fail "own bundle in the assets folder: it is not in the assets"
echo "ok: own bundle in the assets folder"
