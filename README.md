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
* [Help](#help)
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
| 0.79.7 | New | Samsung S21+, Android 15, in part: from 9.0.1 to this fork, then one update; the rollback after a crash with an earlier commit | iPhone 17 simulator, iOS 26.5, in part: from 9.0.1 to this fork, then one update; no rollback. Xcode 26.6 needs a [change in the `Podfile`](#react-native-079-and-xcode-266) |

**Compiled only, should work.** The Android Java code compiles against React Native 0.75.5, 0.76.9, 0.77.3, 0.78.3, 0.79.7, 0.80.3, 0.82.1, 0.83.1 and 0.85.3. Except for 0.79.7 above, no app ran with these versions.

**Not tried.** React Native older than 0.75.5, a real iPhone, Android 10 and older, tvOS, Expo apps, updates that contain only the changed files, and a release for a range of app versions.

The podspec needs iOS 15.5 or tvOS 15.5. On Android the library takes `minSdkVersion`, `compileSdkVersion` and `targetSdkVersion` from your app.

## Install

This fork is on npm as `@updatetheapp/react-native-code-push`. **The version is a beta, 9.1.0-beta.1.** Three things are missing for 9.1.0: a try on a real iPhone, a try with a build from a store, and an app that uses it in production.

Install it under the old name:

```sh
npm install react-native-code-push@npm:@updatetheapp/react-native-code-push
```

npm puts the fork in `node_modules/react-native-code-push`, so imports and the native setup do not change. The same name works with `yarn add` and `pnpm add`. Yarn 1 then writes no version into `package.json`, so give it one: `yarn add react-native-code-push@npm:@updatetheapp/react-native-code-push@9.1.0-beta.1`.

Do not leave out `react-native-code-push@npm:`. The imports and the Android setup look for `react-native-code-push`, and `npm install @updatetheapp/react-native-code-push` does not put the fork there.

If `package.json` lists both `react-native-code-push` and `@updatetheapp/react-native-code-push`, remove the second with `npm uninstall @updatetheapp/react-native-code-push` and install again with the command above. With both, iOS can build without an error and use the native code of the fork with the JavaScript of Microsoft's package.

The other way is a commit from GitHub. Use the full hash, so that every build has the same code:

```sh
npm install react-native-code-push@github:updatetheapp/react-native-code-push#f8f4fda638461d98196bda24c61e240b78bc4359
```

To see which one an app has:

```sh
npm ls react-native-code-push
```

With pnpm, use `pnpm ls react-native-code-push`. After an install with yarn or pnpm, `npm ls` shows the right package but ends with an error.

| Output | The app has |
|---|---|
| `react-native-code-push@npm:@updatetheapp/react-native-code-push@9.1.0-beta.1` | this fork; a commit from GitHub adds its address |
| `react-native-code-push@9.0.1` | Microsoft's package, or this fork from a commit before 9.1.0-beta.1, if the address of this repository follows |

In an app without the fork, `npm install react-native-code-push` installs Microsoft's package. In an app that has the fork, the same command keeps it, but `npm install react-native-code-push@latest` replaces it with Microsoft's package without a warning.

Then do the native setup for each platform, and set the [address of your update server](#update-server):

* [iOS setup](docs/setup-ios.md)
* [Android setup](docs/setup-android.md)

## Upgrade from 9.0.1

1. Remove your own patch for 9.0.1, if you have one.
2. Install the fork with one of the commands [above](#install).
3. Run `pod install` in `ios/`.
4. Check that the app sets the [address of your update server](#update-server).
5. Test first: make a release build with your [staging key](#multi-deployment-testing), install it on a phone and check that it gets an update.
6. Make the build with your production key and ship it through the stores.

The name in your imports, the JavaScript code, the typings, the settings and the native setup stay as they are. The fork reads the data that 9.0.1 left on the device: settings, waiting updates and failed updates.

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

[UTA](https://updatetheapp.com) is a hosted update server that speaks this protocol. The people behind UTA maintain this fork. UTA has no library of its own: the app uses this one. The [setup guide](https://docs.updatetheapp.com/guides/codepush-cli) shows how to use it with UTA.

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

An update contains JavaScript and images. Images that the code loads with `require("./image.png")` come from the update; images that it takes from the native app by name, such as `{ uri: "image" }`, do not. A change in native code, for example a new native module, needs a new store build.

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

`updateDialog` asks the user before an update is installed. The README of 9.0.1 advised against it in App Store apps, because Apple's [guidelines](https://developer.apple.com/app-store/review/guidelines/), 3.2.2 (x), say that apps must not force users to download other apps or to take other store-related actions before they can use the app. The user can decline an optional update, but the dialog for a mandatory update has only one button.

## Known limits

These limits are about an update that ends before it calls `notifyApplicationReady` (or `sync`). `notifyApplicationReady` is another name for `notifyAppReady`.

Each update has a single retry: if the app was closed while the update was starting, and the library does not take this for a crash, the update starts once more before it is rolled back. The option `rollbackRetryOptions` is something else: it lets `sync()` install an update again that was already rolled back.

**Android and iOS**

* If the app is on the screen and is closed in two starts before the update reports ready, a good update is rolled back.
* An update that calls `restartApp()` before it reports ready crashes once at the rollback. The next start is good.

**Android**

* Android 10 and older: a start without a screen that the system ends counts as a failed start.
* A crash handler that ends its own process with `SIGKILL` looks like a kill by the system. The broken update then starts twice.
* An update that hangs after an immediate or mandatory install starts three times, if the first start is killed while the app is on the screen.

**iOS**

* An app with scenes (`UIApplicationSceneManifest`) that is started in the background, for example by a silent push, starts the update again. After more than three such starts in a row the next one uses the single retry, then the update is rolled back. An update that crashes before iOS reports the app on the screen therefore starts up to five times.
* If the app is killed while it is on the screen, a good update is rolled back, as in 9.0.1. iOS does not tell this from a crash.
* Without a bridge, an update that throws while its bundle loads leaves an empty screen, because React Native does not end the app. If the user leaves the app and closes it, the update starts a second time before it is rolled back.
* A SwiftUI app (`App` with `UIApplicationDelegateAdaptor`) needs `UIApplicationSceneManifest` in its `Info.plist`. Without it, an update that fails on its first line is not rolled back and leaves an empty screen at each start.
* A crash in a start in the background does not count until the user opens the app.
* An update that is loaded by a restart in the background, for example with `ON_NEXT_SUSPEND`, is rolled back at the next start if iOS ends the app before the update reports ready. Version 9.0.1 does the same.

## Troubleshooting

The library writes log lines that contain `[CodePush]`, from its native code and from its JavaScript. Both are also written in release builds.

* Android: `adb logcat -s ReactNative ReactNativeJS`. The native lines have the tag `ReactNative`, the lines from JavaScript have the tag `ReactNativeJS`.
* iOS: the Xcode console, or the Console app on the Mac. The native lines use `NSLog`. The lines from JavaScript go through the log of React Native, with the level "info": in the Console app, turn on "Include Info Messages" to see them. With React Native 0.75.5 or newer, neither needs `RCTSetLogThreshold`, unless your app raises that level itself.

| Problem | What to check |
|---|---|
| The check for an update fails or gets no answer | Is the [server address](#update-server) set on this platform? Without it the app asks the retired App Center server. |
| The server answers `404` | Is the deployment key correct? |
| The app finds no update | Does the app version of the release match the installed app? Does the app use the key of the deployment you released to? |
| The update is installed, then the old version is back | Does the update call `sync()` or `notifyAppReady()` at app start? |
| The changes do not show | Is it a release build? A debug build does not run the update. |
| An update for iOS arrives on Android | Use a different deployment key for each platform. |
| The iOS build stops in `fmt` with `call to consteval function ... is not a constant expression` | Is it React Native 0.79 with Xcode 26.6? See [below](#react-native-079-and-xcode-266). |
| TypeScript cannot find the module `react-native-code-push` | Set `"moduleResolution": "bundler"` in `tsconfig.json`. The TypeScript config of React Native has it. TypeScript 5 with `"module": "es6"` and no `moduleResolution` gives this error. |

### React Native 0.79 and Xcode 26.6

React Native 0.79.7 does not build for iOS with Xcode 26.6. The build stops in `Pods/fmt/include/fmt/format-inl.h`. This does not come from CodePush: it is the same with Microsoft's 9.0.1 and with this fork. In `ios/Podfile`, add these lines after `react_native_post_install(...)`, inside the `post_install` block:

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
