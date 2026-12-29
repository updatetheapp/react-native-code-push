# react-native-code-push, maintained fork

This is a maintained fork of Microsoft's [react-native-code-push](https://github.com/microsoft/react-native-code-push) 9.0.1. It is the library inside a React Native app that asks an update server for new JavaScript and images, installs them, and goes back to the previous version when an update fails.

The fork works with the New Architecture without a bridge and with the old architecture. The library finds out at runtime which one the app uses. The JavaScript API, the native setup and the settings are the same as in 9.0.1.

* [Versions](#versions)
* [Install](#install)
* [Upgrade from 9.0.1](#upgrade-from-901)
* [Update server](#update-server)
* [Usage](#usage)
* [Multi-Deployment Testing](#multi-deployment-testing)
* [Store rules](#store-rules)
* [Known limits](#known-limits)
* [Troubleshooting](#troubleshooting)
* [Windows](#windows)
* [License](#license)

Reference: [JavaScript API](docs/api-js.md), [Objective-C API (iOS)](docs/api-ios.md), [Java API (Android)](docs/api-android.md).

## Versions

**Tried.** Release builds that installed updates and rolled back a broken one:

| React Native | Architecture | Android | iOS |
|---|---|---|---|
| 0.89.1 | New | Samsung S21+, Android 15 | iPhone 17 simulator, iOS 26.5 |
| 0.81.6 | Old | Samsung S21+, Android 15 | iPhone 17 simulator, iOS 26.5 |
| 0.81.6 | New | not tried | iPhone 17 simulator, iOS 26.5 |
| 0.79.7 | New | Samsung S21+, Android 15, in part: installing updates and the rollback after a crash, with an earlier commit of this fork | not tried |

**Compiled only, should work.** The Android Java code compiles against React Native 0.75.5, 0.76.9, 0.77.3, 0.78.3, 0.79.7, 0.80.3, 0.82.1, 0.83.1 and 0.85.3. Except for 0.79.7 above, no app ran with these versions.

**Not tried.** React Native older than 0.75.5, a real iPhone, Android 10 and older, tvOS, Expo apps, updates that contain only the changed files, and a release for a range of app versions.

The podspec needs iOS 15.5 or tvOS 15.5. On Android the library takes `minSdkVersion`, `compileSdkVersion` and `targetSdkVersion` from your app.

## Install

This fork is not on npm yet. `npm install react-native-code-push` installs Microsoft's 9.0.1, not this fork.

Install it from GitHub, with a full commit hash so that every build uses the same code:

```sh
npm install react-native-code-push@github:updatetheapp/react-native-code-push#71bf090c59d152b4448fdb4409eaf008b1bf65cf
```

The package name stays `react-native-code-push`, so imports do not change. `package.json` of the fork still says version 9.0.1. To see which one an app has, look for `github:updatetheapp/react-native-code-push` in the `package.json` of the app.

Then do the native setup for each platform, and set the [address of your update server](#update-server):

* [iOS setup](docs/setup-ios.md)
* [Android setup](docs/setup-android.md)

## Upgrade from 9.0.1

1. Remove your own patch for 9.0.1, if you have one.
2. Install the fork with the command above.
3. Run `pod install` in `ios/`.
4. Check that the app sets the [address of your update server](#update-server).
5. Build the app and ship it through the stores.

The package name, the JavaScript code, the typings, the settings and the native setup stay as they are. The fork reads the data that 9.0.1 left on the device: settings, waiting updates and failed updates.

After an upgrade through the app stores, the app first runs the version of the new store build. The updates that were installed before are removed, and the app downloads the current one again. Version 9.0.1 does the same with each new store build.

## Update server

The library does nothing without a server that speaks the CodePush protocol. The default address in the code is `https://codepush.appcenter.ms/`. That was Microsoft's App Center, where CodePush was retired on 2025-03-31. Every app must therefore set its own address and deployment key.

iOS, in `Info.plist`:

```xml
<key>CodePushServerURL</key>
<string>https://your-update-server.example.com/</string>
<key>CodePushDeploymentKey</key>
<string>your-deployment-key</string>
```

Android, in `android/app/src/main/res/values/strings.xml`:

```xml
<string moduleConfig="true" name="CodePushServerUrl">https://your-update-server.example.com/</string>
<string moduleConfig="true" name="CodePushDeploymentKey">your-deployment-key</string>
```

The spelling differs: `URL` on iOS, `Url` on Android. The address and the key come from your update server. Use a different deployment key for each platform.

[UTA](https://updatetheapp.com) is a hosted update server that speaks this protocol. The people behind UTA maintain this fork. UTA has no library of its own: the app uses this one.

## Usage

Wrap the root component:

```javascript
import codePush from "react-native-code-push";

function App() {
  // ...
}

export default codePush(App);
```

The app now checks for an update at each start. It downloads an update in the background and runs it after the next restart. A mandatory update is installed at once, and the app restarts.

### When to check

Pass `checkFrequency` to check also when the app comes back from the background:

```javascript
export default codePush({
  checkFrequency: codePush.CheckFrequency.ON_APP_RESUME,
})(App);
```

To choose the moment yourself, set `codePush.CheckFrequency.MANUAL` and call [`codePush.sync()`](docs/api-js.md#codepushsync), for example from a button:

```javascript
codePush.sync({
  updateDialog: true,
  installMode: codePush.InstallMode.IMMEDIATE,
});
```

### When to install

| `installMode` | The new version runs |
|---|---|
| `ON_NEXT_RESTART` (default) | after the next restart of the app |
| `ON_NEXT_RESUME` | when the user comes back to the app |
| `ON_NEXT_SUSPEND` | the app restarts while it is in the background |
| `IMMEDIATE` (default for mandatory updates) | at once, the app restarts |

`mandatoryInstallMode` sets the same for mandatory updates. All options are in the [JavaScript API](docs/api-js.md#codepushoptions).

### Rollback

An update must report that it started well. The `codePush()` wrapper and `sync()` do this for you. If you use neither at app start, call [`codePush.notifyAppReady()`](docs/api-js.md#codepushnotifyappready) in the code of every update.

If the app ends before that report, the library goes back to the previous version at a later start. By default, `sync()` does not install that failed update again. The [known limits](#known-limits) say how many starts this can take.

### What an update can contain

An update contains JavaScript and images. A change in native code, for example a new native module, needs a new store build.

How you release an update depends on your update server. The app version of the release must match the version of the installed app.

Test updates with a release build. In debug mode the app loads its JavaScript from Metro, not from the update.

## Multi-Deployment Testing

Use one deployment for testing and one for your users, usually `Staging` and `Production`. Release to `Staging`, test the update with a build that has the staging key, then release the same update to `Production`. To give each build type its own key:

* [Android](docs/multi-deployment-testing-android.md)
* [iOS](docs/multi-deployment-testing-ios.md)

One build can also change its deployment at runtime, for example for beta users:

```javascript
codePush.sync({ deploymentKey: userProfile.codePushKey });
```

## Store rules

Apple and Google have rules for code that an app downloads. Read the current text before you release:

* Apple: [App Review Guidelines](https://developer.apple.com/app-store/review/guidelines/), 2.5.2, and the [Developer Program License Agreement](https://developer.apple.com/support/terms/apple-developer-program-license-agreement/), the paragraph "Executable Code".
* Google Play: [Device and Network Abuse](https://support.google.com/googleplay/android-developer/answer/16559646).

## Known limits

Known limits on iOS, if an update ends before it calls `notifyApplicationReady` (or `sync`):

* An app with scenes (`UIApplicationSceneManifest`) that is started in the background, for example by a silent push, starts the update again. After more than three such starts in a row the next one uses the single retry, then the update is rolled back. An update that crashes before iOS reports the app on the screen therefore starts up to five times.
* If the app is killed while it is on the screen, a good update is rolled back, as in 9.0.1. iOS does not tell this from a crash.
* Without a bridge, an update that throws while its bundle loads leaves an empty screen, because React Native does not end the app. If the user leaves the app and closes it, the update starts a second time before it is rolled back.
* A SwiftUI app (`App` with `UIApplicationDelegateAdaptor`) needs `UIApplicationSceneManifest` in its `Info.plist`. Without it, an update that fails on its first line is not rolled back and leaves an empty screen at each start.

`notifyApplicationReady` is another name for `notifyAppReady`.

## Troubleshooting

The library writes log lines that start with `[CodePush]`. Read them with `adb logcat` on Android and in the Xcode console on iOS. React Native hides these logs in iOS release builds. To see them, import `<React/RCTLog.h>` and call this at the top of `application:didFinishLaunchingWithOptions:`:

```objective-c
RCTSetLogThreshold(RCTLogLevelInfo);
```

| Problem | What to check |
|---|---|
| The check for an update fails or gets no answer | Is the [server address](#update-server) set on this platform? Without it the app asks the retired App Center server. |
| The server answers `404` | Is the deployment key correct? |
| The app finds no update | Does the app version of the release match the installed app? Does the app use the key of the deployment you released to? |
| The update is installed, then the old version is back | Does the update call `sync()` or `notifyAppReady()` at app start? |
| The changes do not show | Is it a release build? A debug build does not run the update. |
| An update for iOS arrives on Android | Use a different deployment key for each platform. |

## Windows

Windows is not maintained here. The Windows code and the [Windows setup](docs/setup-windows.md) are those of 9.0.1, and we did not try them.

## License

[MIT](LICENSE.md), Copyright (c) Microsoft Corporation. This fork is not a Microsoft product.
