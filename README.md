# react-native-code-push, maintained fork

This library in your React Native app loads new JavaScript and images from an update server, without a new build in the store. When an update fails at its start, the app goes back to the version before, with [a few exceptions](https://docs.updatetheapp.com/guides/known-limits#rollback).

It is a fork of Microsoft's [react-native-code-push](https://github.com/microsoft/react-native-code-push) 9.0.1, which is archived. The people behind [UTA](https://updatetheapp.com), a hosted update server, maintain it. It speaks the CodePush protocol. We did not test it with other hosted servers.

**The documentation is on [docs.updatetheapp.com](https://docs.updatetheapp.com/guides/library-setup).**

## What was tested

It is a beta, for the New and the old architecture. Our team tested release builds with React Native 0.77.3, 0.81 and 0.89.1 on Android and an iPhone simulator, and with 0.89.1 on one real iPhone (iPhone X, iOS 16.7.10). They installed updates and rolled back a broken one. On iOS, 0.81 ran only with an earlier beta. [Supported versions](https://docs.updatetheapp.com/guides/supported-versions#react-native-code-push) has the details.

Not tested: a real iPhone with iOS 17 or newer, a build from a store, an app made with Expo. A good update can be lost when the app ends before the update has reported.

## Install

**Your app has Microsoft's library, or a package that needs its name?** Do not run this command. Read [what changes](https://docs.updatetheapp.com/guides/library-upgrade) and install under [the old name](https://docs.updatetheapp.com/guides/library-setup#other-installs). Keep only one library.

```sh
npm install @updatetheapp/react-native-code-push
```

## Set up a new app

1. **Android:** add the CodePush lines to `android/app/build.gradle` and `MainApplication.kt`, as in the [Android steps](https://docs.updatetheapp.com/guides/library-setup#2-android).
2. **iOS:** set the lowest version to 15.5, run `pod install`, add a bridging header and load the JavaScript from CodePush, as in the [iOS steps](https://docs.updatetheapp.com/guides/library-setup#3-ios). **The library needs CocoaPods:** create a new app of React Native 0.87 or newer with `--skip-spm`.
3. **Address and key:** set those of your update server, one key for each platform, as in [this step](https://docs.updatetheapp.com/guides/library-setup#set-the-address-and-the-staging-key). With UTA, the keys come from [the CLI](https://docs.updatetheapp.com/guides/library-setup#create-the-apps-and-channels). **Without an address, the app asks Microsoft's App Center, which ended CodePush.**
4. **Wrap the app.**

   ```javascript
   import codePush from "@updatetheapp/react-native-code-push";

   export default codePush(App);
   ```

   This also reports that an update started well. **If your code neither does this nor calls `codePush.sync()` or `codePush.notifyAppReady()` at each start, the phone goes back to the old version.**

Test with a release build. A debug build never shows an update.

**Another server than UTA:** its `package_hash` must not contain a `/`. If your build has a public key, it must be SHA-256 in lowercase hex.

## I want to ...

| | |
|---|---|
| get a first update onto my phone, with UTA | [Quickstart](https://docs.updatetheapp.com/guides/library-setup) |
| choose when updates show, or ask the user | [Show updates](https://docs.updatetheapp.com/guides/apply-an-update#codepush) |
| sign updates | [Code signing](https://docs.updatetheapp.com/guides/code-signing) |
| look up a function or an option | [API](https://docs.updatetheapp.com/guides/library-api) |
| find out why an update does not arrive | [Update not showing](https://docs.updatetheapp.com/guides/phone-has-no-update) |
| repair a build that stops | [The build or a test stops](https://docs.updatetheapp.com/guides/library-setup#the-build-or-a-test-stops) |
| send the app to a store | [Store requirements](https://docs.updatetheapp.com/guides/store-build#react-native-code-push) |
| see what changed | [Release notes](https://github.com/updatetheapp/react-native-code-push/blob/master/CHANGELOG.md) |
| read the old text, or use Windows (not maintained here) | [Documentation of 9.0.1](https://github.com/updatetheapp/react-native-code-push/tree/v9.0.1/docs) |

## Help

- A bug: open an [issue](https://github.com/updatetheapp/react-native-code-push/issues). To change the code, see [CONTRIBUTING](https://github.com/updatetheapp/react-native-code-push/blob/master/CONTRIBUTING.md).
- A security problem: write to us [in private](https://github.com/updatetheapp/react-native-code-push/blob/master/SECURITY.md).
- UTA or its CLI: [feedback](https://github.com/updatetheapp/feedback/issues).

## License

[MIT](https://github.com/updatetheapp/react-native-code-push/blob/master/LICENSE.md), Copyright (c) Microsoft Corporation. This fork is not a Microsoft product.
