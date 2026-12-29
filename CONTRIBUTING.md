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

Then run `pod install` in `ios/` and make a new release build. The native setup is on [docs.updatetheapp.com](https://docs.updatetheapp.com/guides/library-setup).

Do not install the folder of the clone itself. npm makes a link to it, and Metro does not find the library through that link.

## Unit tests for Android

The tests are in `android/app/src/test`. They need a React Native app around them, but no phone and no emulator. They passed with React Native 0.89.1 and Java 17.

1. In an app, install the folder of your clone. For these tests the link is right, because the `.tgz` file has no tests in it.

   ```sh
   npm install react-native-code-push@file:/path/to/your/clone
   ```

2. Add the two lines for `android/settings.gradle` from the [Android setup](https://docs.updatetheapp.com/guides/library-setup#2-android), step 1.
3. In the `android` folder of the app, run:

   ```sh
   ./gradlew :react-native-code-push:testDebugUnitTest
   ```

There are no unit tests for iOS or for the JavaScript code.

## Old end-to-end tests

The folders `test` and `code-push-plugin-testing-framework` and the `npm run test` commands come from Microsoft's 9.0.1. They make an app with React Native 0.71.3 and start emulators. They were not changed for this fork, so a pull request does not need them.

## Pull requests

* Make the pull request against `master`, with one topic.
* Write what you tested: React Native version, architecture, platform, phone or simulator, release or debug build. Test updates with a release build.
* For a change in behaviour, say it in the pull request, so that the documentation changes too. It is in the repository [updatetheapp/docs](https://github.com/updatetheapp/docs), pages `guides/library-...`.
