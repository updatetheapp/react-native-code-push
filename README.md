# react-native-code-push, maintained fork

This library in your React Native app loads new JavaScript and images from an update server, without a new build in the store. When an update fails at its start, the app goes back to the version before.

It is a fork of Microsoft's [react-native-code-push](https://github.com/microsoft/react-native-code-push) 9.0.1, which is archived. The people behind [UTA](https://updatetheapp.com), a hosted update server, maintain it. It speaks the CodePush protocol. We did not test it with other hosted servers.

**The documentation is on [docs.updatetheapp.com](https://docs.updatetheapp.com/guides/library-setup).**

## What was tested

It is a beta, for the New and the old architecture. Release builds with React Native 0.77.3, 0.81 and 0.89.1 installed updates and rolled back a broken one, on Android and an iPhone simulator. [Supported versions](https://docs.updatetheapp.com/guides/supported-versions#react-native-code-push) says which version ran where.

Not tested: a real iPhone, a build from a store, an app made with Expo. We know of no app that uses it in production. A good update can be lost when the app ends before the update has reported: [when this happens](https://docs.updatetheapp.com/guides/known-limits#rollback).

## Install

```sh
npm install @updatetheapp/react-native-code-push
```

**Your app has Microsoft's library, or a package that needs its name?** [Keep the old name](https://docs.updatetheapp.com/guides/library-setup#other-installs), and read [what changes](https://docs.updatetheapp.com/guides/library-upgrade) first.

## Set up a new app

1. **Android.** Add these lines, as the [Android steps](https://docs.updatetheapp.com/guides/library-setup#2-android) show.

   ```groovy
   // android/app/build.gradle, at the end
   apply from: "../../node_modules/@updatetheapp/react-native-code-push/android/codepush.gradle"
   ```

   ```kotlin
   // MainApplication.kt
   import com.microsoft.codepush.react.CodePush
   // in getDefaultReactHost(...)
   jsBundleFilePath = CodePush.getJSBundleFile(),
   ```

2. **iOS.** Set the lowest version to 15.5 in the `Podfile` and in Xcode, and run `pod install`. The library needs CocoaPods: create a new app of React Native 0.87 or newer with `--skip-spm`. Then add these lines, as the [iOS steps](https://docs.updatetheapp.com/guides/library-setup#3-ios) show.

   ```objective-c
   // ios/YourApp/YourApp-Bridging-Header.h
   #import <CodePush/CodePush.h>
   ```

   ```swift
   // SceneDelegate.swift or AppDelegate.swift, in bundleURL(), instead of Bundle.main.url(...)
   CodePush.bundleURL()
   ```

3. **Address and key of your update server.** Android and iOS need different keys.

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

   With another server, put its address here. Its `package_hash` must not contain a `/`.

   **Without an address, the app asks Microsoft's App Center, which ended CodePush.**

4. **Wrap the app.**

   ```javascript
   import codePush from "@updatetheapp/react-native-code-push";

   export default codePush(App);
   ```

   This also reports that an update started well. **If your code neither does this nor calls `codePush.sync()` or `codePush.notifyAppReady()` at each start, the phone goes back to the old version.**

Test with a release build. A debug build never shows an update.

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
