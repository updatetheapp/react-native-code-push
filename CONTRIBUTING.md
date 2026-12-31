# Contributing

A bug or an idea for the library: open an [issue](https://github.com/updatetheapp/react-native-code-push/issues). A security problem: see [SECURITY.md](SECURITY.md). For a larger change, open an issue before you write the code.

## Try a change in an app

Pack the library in the folder of your clone. There is no build step.

```sh
npm pack
```

Install the `.tgz` file in your app, under the old name:

```sh
npm install react-native-code-push@file:/path/to/the-file.tgz
```

Then run `pod install` in `ios/` and make a new release build. The native setup is on docs.updatetheapp.com, with [these changes for the old name](https://docs.updatetheapp.com/guides/library-setup#other-installs).

Do not install the folder of the clone itself. npm makes a link to it, and Metro does not find the library through that link.

## Unit tests for Android

The tests are in `android/app/src/test`. They need a React Native app around them, but no phone and no emulator. They passed with React Native 0.89.1 and Java 17.

With Node, Java 17 and the Android SDK (`ANDROID_HOME`), one command makes such an app in a temporary folder and runs the tests:

```sh
android/run-tests.sh
```

To run them in an app of your own:

1. In the app, install the folder of your clone. For these tests the link is right, because the `.tgz` file has no tests in it.

   ```sh
   npm install react-native-code-push@file:/path/to/your/clone
   ```

2. Add the two lines for `android/settings.gradle` that the [old name](https://docs.updatetheapp.com/guides/library-setup#other-installs) needs.
3. In the `android` folder of the app, run:

   ```sh
   ./gradlew :react-native-code-push:testDebugUnitTest
   ```

## Unit tests for the JavaScript code

They are in `test` and need only Node:

```sh
npm test
```

## Unit tests for iOS

They are in `ios/CodePushTests`. They need a Mac with Xcode, but no simulator:

```sh
ios/CodePushTests/run.sh
```

## Pull requests

GitHub runs the JavaScript and Java unit tests above on each pull request. It runs the iOS tests on a pull request that changes `ios/` or their workflow, and when a maintainer starts them by hand. When no macOS runner comes, a run of `ios/CodePushTests/run.sh` on a Mac is the proof.

* Make the pull request against `master`, with one topic.
* Write what you tested: React Native version, architecture, platform, phone or simulator, release or debug build. Test updates with a release build.
* For a change in behaviour, say it in the pull request, so that the documentation changes too. The documentation is on [docs.updatetheapp.com](https://docs.updatetheapp.com/guides/library-setup).
