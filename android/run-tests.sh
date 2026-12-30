#!/bin/bash
# Runs the Java unit tests of the library. They need a React Native app around them, so this makes one in a
# temporary folder. No phone and no emulator is needed.
#
# Needs: Node, Java 17, the Android SDK (ANDROID_HOME) and a network connection.
set -euo pipefail
version=0.89.1
library="$(cd "$(dirname "$0")/.." && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
cd "$work"

# The app of the React Native template of this version.
npm pack --silent "@react-native-community/template@$version"
tar -xzf ./*.tgz
mv package/template app
cd app
npm install --no-audit --no-fund
# A link to this folder, not a copy, so that the tests run on the files as they are.
npm install --no-audit --no-fund "react-native-code-push@file:$library"

cat >> android/settings.gradle <<'GRADLE'

include ':react-native-code-push'
project(':react-native-code-push').projectDir = new File(rootProject.projectDir, '../node_modules/react-native-code-push/android/app')
GRADLE

cd android
# --rerun runs the tests again when Gradle still has the result of an earlier run.
./gradlew --no-daemon :react-native-code-push:testDebugUnitTest --rerun
