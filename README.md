# react-native-code-push, maintained fork

This library runs inside a React Native app. It asks an update server for new JavaScript and images, installs them, and goes back to the previous version when an update fails. It is a maintained fork of Microsoft's 9.0.1, which is [archived](https://github.com/microsoft/react-native-code-push).

**Status: beta, 9.1.0-beta.2.** Tried in release builds with React Native 0.89.1 on two Samsung phones, an Android emulator and an iPhone simulator, and with 0.81.5 on the Android emulator. 0.88.2 was tried only on the iPhone simulator, shortly before beta.2, and 0.79.7 only with beta.1. Not tried: a real iPhone and Expo. [Details](#versions)

For an app that already has `react-native-code-push`:

```sh
npm install react-native-code-push@npm:@updatetheapp/react-native-code-push@9.1.0-beta.2
```

A new app uses [another name](#install). Both need your own [update server](#update-server).

**Different from 9.0.1**

* The New Architecture works. Microsoft's package [does not support it](https://github.com/microsoft/react-native-code-push#react-native-module-for-codepush).
* The Android code also compiles with React Native after 0.79, [tried](#versions) up to 0.89.1. 9.0.1 does not.
* A broken update is also rolled back when the old bundle called `notifyAppReady()` after the install, or when the app ended during the install.
* When the network is dead, `sync()` on Android fails after 60 seconds. In 9.0.1 it could run for ever.
* On iOS, one HTTP error during a download no longer blocks that update.
* With a public key for code signing, each update must be signed. 9.0.1 did not check every update. See [Security](CHANGELOG.md#security), also if you have no key.

The JavaScript API and the native setup are the same.

[Upgrade](#upgrade-from-901) | [Go back](#go-back-to-microsofts-package) | [Release notes](CHANGELOG.md)

* [Versions](#versions)
* [Install](#install)
* [Upgrade from 9.0.1](#upgrade-from-901)
* [Go back to Microsoft's package](#go-back-to-microsofts-package)
* [Update server](#update-server)
* [Usage](#usage)
* [Multi-Deployment Testing](#multi-deployment-testing)
* [Store rules](#store-rules)
* [Known limits](#known-limits)
* [Troubleshooting](#troubleshooting)
* [Help](#help)
* [Windows](#windows)
* [License](#license)

Reference: [JavaScript API](docs/api-js.md), [Objective-C API (iOS)](docs/api-ios.md), [Java API (Android)](docs/api-android.md).

## Versions

**Tried**, in release builds that installed updates and rolled back a broken one:

| React Native | Architecture | Android | iOS |
|---|---|---|---|
| 0.89.1 | New | Samsung S21+, Android 15; Galaxy A02, Android 11; Android 10 emulator | iPhone 17 simulator, iOS 26.5 |
| 0.88.2, before beta.2 | New | not tried | iPhone 17 simulator, only one case: an update that restarts the app while it starts |
| 0.81.5 | Old | Android 10 emulator | not tried |
| 0.81.6, beta.1 | Old | Samsung S21+, Android 15 | iPhone 17 simulator, iOS 26.5 |
| 0.81.6, beta.1 | New | not tried | iPhone 17 simulator, iOS 26.5 |
| 0.79.7, beta.1 | New | Samsung S21+, Android 15, only the upgrade from 9.0.1 and one update, no rollback | iPhone 17 simulator, iOS 26.5, only the upgrade from 9.0.1 and one update, no rollback. Xcode 26.6 needs a [change in the `Podfile`](#react-native-079-and-xcode-266) |

Rows without such a note are beta.2. With 0.89.1, on Android and the iPhone simulator, we tried full updates and small ones (only the changed files), all install modes, a rollback after a crash, a dead network, and an app that ended during an install. Not tried on the S21+: small updates, ON_NEXT_RESTART, a dead network. On the emulator: ON_NEXT_RESTART. On the A02: an app that ended during an install. With 0.81.5 we tried updates with IMMEDIATE, ON_NEXT_RESUME and restartApp(), a rollback after a crash, and a new store build over an old one.

**Compiled only.** The Android Java code of beta.1 compiles against React Native 0.75.5, 0.76.9, 0.77.3, 0.78.3, 0.79.7, 0.80.3, 0.82.1, 0.83.1 and 0.85.3. No app ran with them, except 0.79.7.

**Not tried.** React Native older than 0.75.5, 0.79 with the Old Architecture, a real iPhone, Android 9 and older, tvOS, Expo apps, real push messages, a build from a store, and a release for a range of app versions. No app that uses it in production is known.

The podspec needs iOS 15.5 or tvOS 15.5. On Android the library takes `minSdkVersion`, `compileSdkVersion` and `targetSdkVersion` from your app.

## Install

Take one of two ways, never both in one app.

**An app that has `react-native-code-push`** keeps the old name. Imports and native setup do not change:

```sh
npm install react-native-code-push@npm:@updatetheapp/react-native-code-push@9.1.0-beta.2
```

**A new app** uses the own name of the fork:

```sh
npm install @updatetheapp/react-native-code-push@9.1.0-beta.2
```

The examples and the setup pages use the old name, so change three things:

* Import from `@updatetheapp/react-native-code-push`.
* In `android/app/build.gradle`, the line is `apply from: "../../node_modules/@updatetheapp/react-native-code-push/android/codepush.gradle"`.
* Leave out the lines for `android/settings.gradle`. The React Native CLI finds the library without them.

We tried the own name only in Android builds with React Native 0.89.1, not on iOS.

`yarn add` and `pnpm add` take the same names.

**An app that has `@code-push-next/react-native-code-push`**, deprecated on npm: remove it with `npm uninstall`, install the old name, and change the imports and both Gradle files as in the [Android setup](docs/setup-android.md). Never keep both libraries. This fork has no Expo plugin, so do not move an Expo app yet. We did not try this move.

To see what an app has, use `npm ls react-native-code-push @updatetheapp/react-native-code-push @code-push-next/react-native-code-push` (with pnpm: `pnpm ls`). If it lists more than one, keep only one. With the fork and Microsoft's package, iOS can build without an error and mix the code of both.

| Output | The app has |
|---|---|
| `react-native-code-push@npm:@updatetheapp/react-native-code-push@9.1.0-beta.2` or `@updatetheapp/react-native-code-push@9.1.0-beta.2` | this fork |
| `react-native-code-push@9.0.1` | Microsoft's package |

`npm install react-native-code-push@latest` replaces the fork with Microsoft's package without a warning.

Then do the native setup for each platform, and set the [address of your update server](#update-server):

* [iOS setup](docs/setup-ios.md)
* [Android setup](docs/setup-android.md)

## Upgrade from 9.0.1

**Check three things first:**

* **Each start of the app must call `sync()` or `notifyAppReady()`.** The `codePush()` wrapper does it. If your app calls it only after an install, good updates are now rolled back.
* **iOS: does each start call `disallowRestart()`, `restartApp()` and then `allowRestart()`?** Such an app now restarts in a loop.
* **Does your build have a public key for code signing?** First check that your releases are signed zips, then ship the new build. It refuses everything else. [What else changes with a key](CHANGELOG.md#security)

**Your update server:** a `package_hash` with a `/` is now refused. [What else works differently](CHANGELOG.md#works-differently-now)

1. Remove your own patch for 9.0.1, if you have one.
2. Install the fork under the [old name](#install).
3. Run `pod install` in `ios/`.
4. Check that the app sets the [address of your update server](#update-server).
5. Test first: make a release build with your [staging key](#multi-deployment-testing), install it on a phone and check that it gets an update.
6. Make the build with your production key and ship it through the stores.

At its first start, the new store build removes the updates that were installed before and runs its own JavaScript. Then it downloads the current update again.

Each update contains the JavaScript part of this library. So keep the old code for users who still have the old store version, and release updates for them from it. We did not try a mix.

## Go back to Microsoft's package

9.0.1 does not have the [security fixes](CHANGELOG.md#security) of this fork.

1. Run `npm install react-native-code-push@9.0.1`. It replaces the fork under the old name. If the app uses the own name, first run `npm uninstall @updatetheapp/react-native-code-push`, and change the imports and the line in `android/app/build.gradle` back.
2. Check that `android/settings.gradle` has the lines from the [Android setup](docs/setup-android.md). 9.0.1 needs them.
3. Turn off the New Architecture. 9.0.1 does not support it. React Native 0.82 and newer cannot turn it off, so an app with these versions cannot go back. For Android, 9.0.1 also does not compile with React Native 0.80 or newer.
4. Run `pod install` in `ios/`, test a release build and ship it through the stores.

At its first start, this build removes the updates that the fork installed and runs its own JavaScript. Then it asks the server for an update for its app version. This is from the code of 9.0.1, we did not try it.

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

[UTA](https://updatetheapp.com) is a hosted update server that speaks this protocol. The people behind UTA maintain this fork. The [setup guide](https://docs.updatetheapp.com/guides/codepush-cli) shows how to use it with UTA.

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

An update must report that it started well. The `codePush()` wrapper and `sync()` do this for you. If you use neither at app start, call [`codePush.notifyAppReady()`](docs/api-js.md#codepushnotifyappready) at each start.

If the app ends before that report, the library goes back to the previous version at a later start. By default, `sync()` does not install that failed update again. The [known limits](#known-limits) say when this also hits a good update.

### What an update can contain

An update contains JavaScript and images. Images that the code loads with `require("./image.png")` come from the update; images that it takes from the native app by name, such as `{ uri: "image" }`, do not. A change in native code needs a new store build.

How you release an update depends on your update server. The app version of the release must match the version of the installed app.

## Multi-Deployment Testing

Use one deployment for testing and one for your users, usually `Staging` and `Production`. Release to `Staging`, test the update with a release build that has the staging key, then release the same update to `Production`. To give each build type its own key:

* [Android](docs/multi-deployment-testing-android.md)
* [iOS](docs/multi-deployment-testing-ios.md)

One build can also change its deployment at runtime:

```javascript
codePush.sync({ deploymentKey: userProfile.codePushKey });
```

## Store rules

Apple and Google have rules for code that an app downloads. Read the current text before you release:

* Apple: [App Review Guidelines](https://developer.apple.com/app-store/review/guidelines/), 2.5.2, and the [Developer Program License Agreement](https://developer.apple.com/support/terms/apple-developer-program-license-agreement/), the paragraph "Executable Code".
* Google Play: [Device and Network Abuse](https://support.google.com/googleplay/android-developer/answer/16559646).

`updateDialog` asks the user before an update is installed. For an App Store app, read 3.2.2 (x) of the guidelines first.

## Known limits

These limits are about an update that ends before it calls `notifyAppReady()` or `sync()`. If this does not look like a crash, the update gets one more start before the rollback.

* A good update that ends in two visible starts before it reports ready, no matter who ends it, is rolled back, and `sync()` ignores it from then on. Call `notifyAppReady()` or `sync()` at the start of the app, not after a login. ([#60](https://github.com/updatetheapp/react-native-code-push/issues/60))
* iOS: if the app is killed while it is on the screen, a good update is rolled back. iOS does not tell this from a crash.
* iOS: a SwiftUI app (`App` with `UIApplicationDelegateAdaptor`) needs `UIApplicationSceneManifest` in its `Info.plist`. Without it, an update that fails on its first line is not rolled back and leaves an empty screen at each start.
* iOS: with `ON_NEXT_SUSPEND` and no delay, a good update can be rolled back for good if the app ends in the background before the update reports ready. Report ready at the start, or set `minimumBackgroundDuration` to 3 seconds or more. ([#59](https://github.com/updatetheapp/react-native-code-push/issues/59))

Rare cases are in the [release notes](CHANGELOG.md#known-limits).

## Troubleshooting

The library writes log lines that contain `[CodePush]`, also in release builds.

* Android: `adb logcat -s ReactNative ReactNativeJS`. The second tag is for the lines from JavaScript.
* iOS: the Xcode console, or the Console app on the Mac. There, turn on "Include Info Messages" to see the lines from JavaScript.

| Problem | What to check |
|---|---|
| npm warns: `code-push@4.2.3: Package no longer supported` | You can ignore it. The library needs this package from Microsoft for the requests to the update server. Do not replace it. |
| The check for an update fails or gets no answer | Is the [server address](#update-server) set on this platform? Without it the app asks the retired App Center server. |
| The server answers `404` | Is the deployment key correct? |
| The app finds no update | Does the app version of the release match the installed app? Does the app use the key of the deployment you released to? |
| The update is installed, then the old version is back | Does the update call `sync()` or `notifyAppReady()` at app start? |
| The changes do not show | Is it a release build? A debug build does not run the update. |
| The iOS build stops in `fmt` with `call to consteval function ... is not a constant expression` | Is it React Native 0.79 with Xcode 26.6? See [below](#react-native-079-and-xcode-266). |
| TypeScript cannot find the module `react-native-code-push` | Set `"moduleResolution": "bundler"` in `tsconfig.json`. |

### React Native 0.79 and Xcode 26.6

React Native 0.79.7 does not build for iOS with Xcode 26.6. It is the same with Microsoft's 9.0.1. In `ios/Podfile`, add these lines after `react_native_post_install(...)`, inside the `post_install` block:

```ruby
installer.pods_project.targets.select { |t| t.name == 'fmt' }.each do |t|
  t.build_configurations.each { |c| c.build_settings['CLANG_CXX_LANGUAGE_STANDARD'] = 'c++17' }
end
```

Then run `pod install` in `ios/` and build again.

## Help

* A bug in the library: open an [issue](https://github.com/updatetheapp/react-native-code-push/issues) in this repository.
* A security problem: do not open an issue, see [SECURITY.md](SECURITY.md).
* A question about UTA, its server or its CLI: write to [UTA feedback](https://github.com/updatetheapp/feedback/issues).

## Windows

Windows is not maintained here. The Windows code and the [Windows setup](docs/setup-windows.md) are those of 9.0.1, and we did not try them.

## License

[MIT](LICENSE.md), Copyright (c) Microsoft Corporation. This fork is not a Microsoft product.
