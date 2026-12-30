# react-native-code-push, maintained fork

This library runs inside a React Native app. It asks an update server for new JavaScript and images, installs them, and goes back to the previous version when an update fails. It is a maintained fork of Microsoft's 9.0.1, which is [archived](https://github.com/microsoft/react-native-code-push).

**Status: beta, 9.1.0-beta.2.** Tried in release builds with React Native 0.77.3 and 0.89.1 on two Samsung phones, an Android emulator and an iPhone simulator, and with 0.81.5 only on Android. Not tried: a real iPhone and Expo. [Details](#versions)

For an app that already has `react-native-code-push`:

```sh
npm install react-native-code-push@npm:@updatetheapp/react-native-code-push@9.1.0-beta.2
```

The fixes need a new store build: [what you have to do](#upgrade-from-microsofts-library).

A new app uses [another name](#install). Both need your own [update server](#update-server).

**Different from 9.0.1**

* The New Architecture works. Microsoft's package [does not support it](https://github.com/microsoft/react-native-code-push#react-native-module-for-codepush).
* The Android code also compiles with React Native after 0.79, [tried](#versions) up to 0.89.1. 9.0.1 does not.
* A broken update is also rolled back when the old bundle called `notifyAppReady()` after the install, or when the app ended during the install.
* With a dead network, `sync()` on Android fails after 60 seconds and no longer runs for ever.
* On iOS, one HTTP error during a download no longer blocks that update.
* Two [security problems](CHANGELOG.md#security) are fixed. One, about deleted files, affects you also without code signing.

The JavaScript API and the native setup are the same.

* [Versions](#versions)
* [Install](#install)
* [Upgrade from Microsoft's library](#upgrade-from-microsofts-library)
* [Go back to Microsoft's package](#go-back-to-microsofts-package)
* [Update server](#update-server)
* [Usage](#usage)
* [Multi-Deployment Testing](#multi-deployment-testing)
* [Store rules](#store-rules)
* [Known limits](#known-limits)
* [Troubleshooting](#troubleshooting)
* [Help](#help)

[Release notes](CHANGELOG.md). Reference: [JavaScript API](docs/api-js.md), [Objective-C API (iOS)](docs/api-ios.md), [Java API (Android)](docs/api-android.md).

## Versions

**Tried**, in release builds that installed updates and rolled back a broken one:

| React Native | Architecture | Android | iOS |
|---|---|---|---|
| 0.89.1 | New | Samsung S21+, Android 15; Galaxy A02, Android 11; Android 10 and 17 emulators | iPhone 17 simulator, iOS 26.5 |
| 0.88.2, before beta.2 | New | not tried | iPhone 17 simulator, only one case |
| 0.81.5 | Old | Android 10 emulator | not tried |
| 0.77.3 | Old, Hermes off | Galaxy A02, Android 11, upgrade from 8.3.1, against updatetheapp.com; Samsung S21+, Android 15; Android 17 emulator | iPhone 17 simulator, iOS 26.5, only full `IMMEDIATE` updates, [changed `Podfile`](#react-native-077-and-079-with-xcode-266) |
| 0.81.6, beta.1 | Old | Samsung S21+, Android 15 | iPhone 17 simulator, iOS 26.5 |
| 0.81.6, beta.1 | New | not tried | iPhone 17 simulator, iOS 26.5 |
| 0.79.7, beta.1, only the upgrade from 9.0.1 and one update, no rollback | New | Samsung S21+, Android 15 | iPhone 17 simulator, iOS 26.5, [changed `Podfile`](#react-native-077-and-079-with-xcode-266) |

Rows without such a note are beta.2. With 0.89.1, on Android and the iPhone simulator, we tried full updates and small ones (only the changed files), all install modes, a rollback after a crash, a dead network, and an app that ended during an install. Not every version and device ran every case.

**Compiled only.** The Android code of beta.1 compiles against nine versions of React Native from 0.75.5 to 0.85.3, that of beta.2 also against 0.86.3, 0.87.1, 0.88.2 and 0.89.1.

**Not tried.** React Native older than 0.75.5, 0.79 with the Old Architecture, a real iPhone, Android 9 and older, tvOS, Expo apps, real push messages, a build from a store, and a release for a range of app versions. No app that uses it in production is known.

The podspec needs iOS 15.5 or tvOS 15.5. On Android the library takes `minSdkVersion`, `compileSdkVersion` and `targetSdkVersion` from your app.

## Install

**An app that has `react-native-code-push`** keeps the old name. Imports do not change:

```sh
npm install react-native-code-push@npm:@updatetheapp/react-native-code-push@9.1.0-beta.2
```

**A new app** uses the own name of the fork:

```sh
npm install @updatetheapp/react-native-code-push@9.1.0-beta.2
```

The examples and the setup pages use the old name, so change four things:

* Import from `@updatetheapp/react-native-code-push`.
* In `android/app/build.gradle`, the line is `apply from: "../../node_modules/@updatetheapp/react-native-code-push/android/codepush.gradle"`.
* Leave out the lines for `android/settings.gradle`.
* In a Jest mock, use the own name too.

We tried the own name with 0.89.1, in a release build on a Galaxy S21+ with Android 15 and on the iPhone 17 simulator with iOS 26.5. On both, a full update installed and a broken one was rolled back. On the S21+, a small update with only the changed files installed too.

**An app that has `@code-push-next/react-native-code-push`**, deprecated on npm: remove it with `npm uninstall`, install the old name, and change the imports and both Gradle files as in the [Android setup](docs/setup-android.md). Never keep both libraries. This fork has no Expo plugin, so do not move an Expo app yet. We did not try this move.

To see what an app has, use `npm ls react-native-code-push @updatetheapp/react-native-code-push @code-push-next/react-native-code-push` (with pnpm: `pnpm ls`). If it lists more than one, keep only one. iOS can build without an error and mix the code of both.

| Output | The app has |
|---|---|
| `react-native-code-push@npm:@updatetheapp/react-native-code-push@9.1.0-beta.2` or `@updatetheapp/react-native-code-push@9.1.0-beta.2` | this fork |
| `react-native-code-push@8.3.1` or `react-native-code-push@9.0.1` | Microsoft's package |

`npm install react-native-code-push@latest` replaces the fork with Microsoft's package without a warning.

The library needs CocoaPods. The Community CLI makes new apps of React Native 0.89 with Swift Package Manager: create the app with `--skip-spm`.

Then do the native setup for each platform, and set the [address of your update server](#update-server):

* [iOS setup](docs/setup-ios.md)
* [Android setup](docs/setup-android.md)

<a id="upgrade-from-901"></a>

## Upgrade from Microsoft's library

For 8.3.1 and 9.0.1:

| Part | What you have to do |
|---|---|
| Your app | One new store build that [meets the store rules of today](https://docs.updatetheapp.com/guides/store-build). An update over CodePush cannot bring the fixes. Change the `react-native-code-push` line in `package.json` and raise the app version. Raise the lowest iOS version to 15.5, in the [`Podfile`](docs/setup-ios.md) and in Xcode |
| The tool that releases updates | Nothing. With a public key in the build, sign each release |
| Your update server | Nothing, unless it sends a `package_hash` with a `/`, for example in Base64. With a public key in the build, the hash must be SHA-256 in hex, with small letters |
| Users who keep the old build | Go on releasing updates for the old app version, from the old code. These users do not get the fixes |

**Check three things first:**

* **Each start of the app must call `sync()` or `notifyAppReady()`.** The `codePush()` wrapper does it. If your app calls it only after an install, good updates are now rolled back.
* **iOS: does each start call `disallowRestart()`, `restartApp()` and then `allowRestart()`?** Such an app now restarts in a loop.
* **Does your build have a public key for code signing?** The new build refuses each release that is not a [signed zip](CHANGELOG.md#security). Check your releases before you ship it. Without a key, unsigned releases still work.

Then:

1. Remove your own patch for Microsoft's library, if you have one.
2. Run the [install command](#install) for the old name, `react-native-code-push`.
3. Run `pod install` in `ios/`.
4. Check that the app sets the [address of your update server](#update-server).
5. Test first: make a release build with your [staging key](#multi-deployment-testing), install it on a phone and check that it gets an update.
6. Raise the app version, make the build with your production key and ship it through the stores. With the same version, the server sends the last update of the old build again, and its old JavaScript replaces the new.

The first start of the new build removes the installed updates and runs the JavaScript of the build.

Do not release one update for both app versions: each update contains the JavaScript part of this library.

We tried the move from 8.3.1 only on Android with the [Old Architecture](#versions).

[What works differently](CHANGELOG.md#works-differently-now)

## Go back to Microsoft's package

9.0.1 does not have the [security fixes](CHANGELOG.md#security) of this fork.

1. Run `npm install react-native-code-push@9.0.1`. It replaces the fork under the old name. If the app uses the own name, first run `npm uninstall @updatetheapp/react-native-code-push`, and change the imports and the line in `android/app/build.gradle` back.
2. Check that `android/settings.gradle` has the lines from the [Android setup](docs/setup-android.md). 9.0.1 needs them.
3. Turn off the New Architecture. An app with React Native 0.82 or newer cannot do this, so it cannot go back. For Android, 9.0.1 also does not compile with 0.80 or newer.
4. Run `pod install` in `ios/`, test a release build and ship it through the stores.

Not tried. By its code, its first start removes the updates that the fork installed.

## Update server

The library needs a server that speaks the CodePush protocol. The default address in the code, `https://codepush.appcenter.ms/`, was Microsoft's App Center, which ended CodePush on 2025-03-31. Every app must set its own address and deployment key.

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

The spelling differs: `URL` on iOS, `Url` on Android. Use a different deployment key for each platform.

[UTA](https://updatetheapp.com) is a hosted server for this protocol. The people behind UTA maintain this fork. [Setup guide](https://docs.updatetheapp.com/guides/codepush-cli).

## Usage

Wrap the root component:

```javascript
import codePush from "react-native-code-push";

function App() {
  // ...
}

export default codePush(App);
```

The app now checks at each start, downloads an update in the background and runs it after the next restart.

### When to check

Pass `checkFrequency` to check also when the app comes back from the background:

```javascript
export default codePush({
  checkFrequency: codePush.CheckFrequency.ON_APP_RESUME,
})(App);
```

To choose the moment yourself, set `codePush.CheckFrequency.MANUAL` and call [`codePush.sync()`](docs/api-js.md#codepushsync):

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

`mandatoryInstallMode` sets the same for mandatory updates. All options: [JavaScript API](docs/api-js.md#codepushoptions).

### Rollback

An update must report that it started well. The `codePush()` wrapper and `sync()` do this for you. If you use neither at app start, call [`codePush.notifyAppReady()`](docs/api-js.md#codepushnotifyappready) at each start.

If the app ends before that report, the library goes back to the previous version at a later start. By default, `sync()` does not install that failed update again. This can also hit [a good update](#known-limits).

### What an update can contain

An update contains JavaScript and images. Images that the code loads with `require("./image.png")` come from the update; images that it takes from the native app by name, such as `{ uri: "image" }`, do not. A change in native code needs a new store build.

The app version of the release must match the installed app.

## Multi-Deployment Testing

Release to `Staging`, test the update with a release build that has the staging key, then release the same update to `Production`. To give each build type its own key:

* [Android](docs/multi-deployment-testing-android.md)
* [iOS](docs/multi-deployment-testing-ios.md)

## Store rules

* Apple: [App Review Guidelines](https://developer.apple.com/app-store/review/guidelines/), 2.5.2, and the [Developer Program License Agreement](https://developer.apple.com/support/terms/apple-developer-program-license-agreement/), the paragraph "Executable Code".
* Google Play: [Device and Network Abuse](https://support.google.com/googleplay/android-developer/answer/16559646).

Before you use `updateDialog` in an App Store app, read 3.2.2 (x) of the guidelines.

The library sends an id of the installation and the result of each update to your update server. Name them in the stores. App Store Connect, if the server keeps them, as UTA does: Device ID and Other Diagnostic Data, for App Functionality and Analytics, not used for tracking. Answer "linked to the user" if your server joins the id with an account. Apple also counts "personal data" under privacy law as linked. Google Play, also if it does not keep them: Device or other IDs, and Diagnostics.

## Known limits

These limits are about an update that ends before it calls `notifyAppReady()` or `sync()`. If this does not look like a crash, the update gets one more start before the rollback.

* A good update that ends in two visible starts before it reports ready, no matter who ends it, is rolled back, and `sync()` ignores it from then on. Call `notifyAppReady()` or `sync()` at the start of the app, not after a login. ([#60](https://github.com/updatetheapp/react-native-code-push/issues/60))
* iOS: if the app is killed while it is on the screen, a good update is rolled back. iOS does not tell this from a crash.
* iOS: a SwiftUI app (`App` with `UIApplicationDelegateAdaptor`) needs `UIApplicationSceneManifest` in its `Info.plist`. Without it, an update that fails on its first line is not rolled back and leaves an empty screen at each start.
* iOS: with `ON_NEXT_SUSPEND` and no delay, a good update can be rolled back for good if the app ends in the background before the update reports ready. Report ready at the start, or set `minimumBackgroundDuration` to 3 seconds or more. ([#59](https://github.com/updatetheapp/react-native-code-push/issues/59))

Rare cases are in the [release notes](CHANGELOG.md#known-limits).

## Troubleshooting

The library writes log lines that contain `[CodePush]`, also in release builds.

* Android: `adb logcat -s ReactNative ReactNativeJS`.
* iOS: the Xcode console, or the Console app on the Mac. There, turn on "Include Info Messages" for the lines from JavaScript.

| Problem | What to check |
|---|---|
| npm warns: `code-push@4.2.3: Package no longer supported` | Ignore it. The library needs this package. |
| The check for an update fails or gets no answer | Is the [server address](#update-server) set on this platform? Without it the app asks the retired App Center server. On Android 17, an app with target 37 needs the granted permission `ACCESS_LOCAL_NETWORK` to reach a server in your own network. Without it the check fails after 60 seconds. |
| The server answers `404` | Is the deployment key correct? |
| The app finds no update | Does the app version of the release match the installed app? Does the app use the key of the deployment you released to? |
| The update is installed, then the old version is back | Does the update call `sync()` or `notifyAppReady()` at app start? |
| The changes do not show | Is it a release build? A debug build does not run the update. |
| The iOS build stops in `fmt` with `call to consteval function ... is not a constant expression` | Is it React Native 0.77 or 0.79 with Xcode 26.6? See [below](#react-native-077-and-079-with-xcode-266). |
| TypeScript cannot find the module `react-native-code-push` | Set `"moduleResolution": "bundler"` in `tsconfig.json`. |

### React Native 0.77 and 0.79 with Xcode 26.6

React Native 0.77.3 and 0.79.7 do not build for iOS with Xcode 26.6. In `ios/Podfile`, add these lines after `react_native_post_install(...)`, inside the `post_install` block:

```ruby
installer.pods_project.targets.select { |t| t.name == 'fmt' }.each do |t|
  t.build_configurations.each { |c| c.build_settings['CLANG_CXX_LANGUAGE_STANDARD'] = 'c++17' }
end
```

Then run `pod install` in `ios/`.

## Help

* A bug in the library: open an [issue](https://github.com/updatetheapp/react-native-code-push/issues).
* A security problem: do not open an issue, see [SECURITY.md](SECURITY.md).
* A question about UTA: write to [UTA feedback](https://github.com/updatetheapp/feedback/issues).

## Windows

Not maintained or tried. Code and [setup](docs/setup-windows.md) are those of 9.0.1.

## License

[MIT](LICENSE.md), Copyright (c) Microsoft Corporation. This fork is not a Microsoft product.
