# react-native-code-push, maintained fork

This library in your React Native app loads new JavaScript and images from an update server, without a new build in the store. When an update fails at its start, the app goes back to the version before.

It is a fork of Microsoft's [react-native-code-push](https://github.com/microsoft/react-native-code-push) 9.0.1, which Microsoft no longer maintains. [UTA](https://updatetheapp.com), a hosted update server, maintains it. It speaks the CodePush protocol. Other hosted servers can work too, but we did not test them.

**All documentation is on [docs.updatetheapp.com](https://docs.updatetheapp.com/guides/library-setup).**

## Is it ready for my app?

It is a beta, 9.1.0-beta.1, for the New and the old architecture.

| React Native | Tested on an Android phone and an iPhone simulator |
|---|---|
| 0.89.1 | Updates and rollback |
| 0.81.6 | Updates and rollback, before the npm package was made. Android: only the old architecture |
| 0.79.7 | The change from 9.0.1 and one update |
| 0.75.5, 0.76.9, 0.77.3, 0.78.3, 0.80.3, 0.82.1, 0.83.1, 0.85.3 | No app ran. Only the Android code was compiled |

Not tested: a real iPhone, a build from a store, an Expo app. We know of no app that uses it in production yet. A good update can be lost when the app is closed right at its start, on iOS more easily than on Android. See [all tests and limits](https://docs.updatetheapp.com/guides/library-limits).

## Install

```sh
npm install react-native-code-push@npm:@updatetheapp/react-native-code-push
```

The part before `@npm:` is the folder name, so imports, Gradle paths and other packages keep working.

**An app with 9.0.1** needs this, `pod install` in `ios` and a new build. It needs the fork from React Native 0.80 on, where 9.0.1 does not build, and better also on older versions with the New Architecture. New native files from a React Native upgrade need the CodePush lines again. See [Change from 9.0.1](https://docs.updatetheapp.com/guides/library-upgrade).

## Set up a new app

1. **Native setup.** Android: two Gradle files and `MainApplication.kt`. iOS: version 15.5, `pod install`, a bridging header and `SceneDelegate.swift`. Steps: [Android](https://docs.updatetheapp.com/guides/library-setup#2-android) and [iOS](https://docs.updatetheapp.com/guides/library-setup#3-ios).

2. **Address and key of your update server.** The key says which updates the app gets. Android and iOS need different ones.

   ```xml
   <!-- android/app/src/main/res/values/strings.xml -->
   <string moduleConfig="true" name="CodePushServerUrl">https://updatetheapp.com</string>
   <string moduleConfig="true" name="CodePushDeploymentKey">YOUR-ANDROID-KEY</string>
   ```

   ```xml
   <!-- ios/YourApp/Info.plist -->
   <key>CodePushServerURL</key>
   <string>https://updatetheapp.com</string>
   <key>CodePushDeploymentKey</key>
   <string>YOUR-IOS-KEY</string>
   ```

   **Without an address, the app asks Microsoft's App Center, which ended CodePush on 2025-03-31.**

3. **Wrap the app.**

   ```javascript
   import codePush from 'react-native-code-push';

   export default codePush(App);
   ```

   This also reports that an update started well. **If your code neither does this nor calls `codePush.sync()` or `codePush.notifyAppReady()`, the phone goes back to the old version.**

Test with a release build. A debug build never shows an update.

## I want to ...

| | |
|---|---|
| get a first update onto my phone, with UTA | [Set up and publish](https://docs.updatetheapp.com/guides/codepush-cli) |
| choose when updates show, ask the user, sign updates | [Use the library](https://docs.updatetheapp.com/guides/library-usage) |
| look up a function or an option | [API](https://docs.updatetheapp.com/guides/library-api) |
| find out why an update does not arrive | [A phone does not get the update](https://docs.updatetheapp.com/guides/phone-has-no-update) |
| repair a build that stops | [The build or a test stops](https://docs.updatetheapp.com/guides/library-setup#the-build-or-a-test-stops) |
| read the old text, or use Windows (not maintained here) | [Documentation of 9.0.1](https://github.com/updatetheapp/react-native-code-push/tree/v9.0.1#readme) |

## Help

- A bug: open an [issue](https://github.com/updatetheapp/react-native-code-push/issues). To change the code, see [CONTRIBUTING](https://github.com/updatetheapp/react-native-code-push/blob/master/CONTRIBUTING.md).
- A security problem: write to us [in private](https://github.com/updatetheapp/react-native-code-push/blob/master/SECURITY.md).
- UTA or its CLI: [feedback](https://github.com/updatetheapp/feedback/issues).

## License

[MIT](https://github.com/updatetheapp/react-native-code-push/blob/master/LICENSE.md), Copyright (c) Microsoft Corporation. This fork is not a Microsoft product.
