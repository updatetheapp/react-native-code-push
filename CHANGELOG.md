# Release notes

## 9.1.0

Not released yet. Changes since 9.1.0-beta.2. The native code changed, so you need a new store build.

### Smaller downloads

- The JavaScript file of an update can now come as a patch for the one that the phone already has, from the installed update or from the store build. Nothing changes in your app, and nothing changes until your update server sends patches: the requests are the same as before, and a server that does not know patches works as before.
  - The server adds a list to `update_info` in the answer of the update check: `"bundle_patches": [{ "version": 1, "base_hash": "<SHA-256 of the old JavaScript file>", "url": "https://..." }]`. Without the list the phone downloads the full update, so the server can switch patches off at any time. `CodePushBundlePatch.java` describes the zip at this address.
  - The phone tries a patch once for each update, and gives up after 15 seconds without data or after two minutes in total. On Android a connection that goes silent just before the end can add up to 15 seconds. If anything goes wrong, it downloads the full update at once, and a failed patch never blocks an update.
  - When `clearUpdates()` runs during the download, or the patch has only the changed files and another version was installed in the meantime, the download fails and no full update starts. The next check tries again.
  - After a failed patch the download progress starts again once, with the total of the full update. The completed event comes only at the end.
  - All checks of an update stay, also the one of the signature. With a patch the hash of the content is always checked, also without `CodePushVerifyUpdateHash`.
  - New: `bundlePatchResult` in the package that `download()` gives. It is `applied`, or it says why the full update was used. The library does not send it to the server.
  - Only an app with the native code of 9.1.0 uses patches. On an older native part, JavaScript ignores the list.

### Fixed on Android

- A failed download could remove the update to go back to. If the next update was then broken, the bundle of the store build ran. Each download now has its own folder, also when two run at the same time, for example after `restartApp()` during a download. The update replaces the old folder only when it is complete and checked. What a broken download leaves is removed at once. If the app ended during the download, it is removed at a start one hour or more after the last write. This is also true for an update that is refused. ([#52], [#57])
- Android 11 and newer: a good update that the user or the system ended twice before it reported ready was rolled back and blocked. Such an end no longer counts against the update, up to three times. A crash or a frozen app (ANR) rolls back at the next start, as before. ([#60])
- Android 14 and newer: an update with a file name that Android refuses, for example `../x`, was downloaded again at each check. Now it counts as a failed update and is downloaded once. ([#65])
- The app crashed at each start when the JavaScript file of an installed update was missing or empty. When its whole folder was gone, the bundle of the store build ran, and not the update before. Now it goes back to the update before, or to the bundle of the store build when that one is not complete either. The update is not blocked, so the phone can download it again. If the file gets lost again, the update restarts the running app only once. ([#84])
- An update was deleted while it ran, when the server had gone back to it and then released the next one. Images disappeared, and after a crash of the next update the bundle of the store build ran. ([#86])
- A web page instead of the update, for example the login page of a Wi-Fi or a redirect from `https` to `http`, was installed as an update. The app crashed, and the good update was blocked. Now it is a failed download, and the next check tries again. This is also true for an app with a public key. Only an answer with status 200 is an update, and an empty one is not. A zip with an empty JavaScript file counts as a failed update and is downloaded once. The errors of a download name the address without its parameters, because some file stores put an access token there. ([#87])
- With `updateDialog`, the dialog was lost when Android closed the activity, for example after a change of the font size. From then on the app got no update until its process ended. Now the next activity shows the dialog again. ([#88])
- An update that the phone refuses, for example because of its signature, was logged as "previously rolled back" and not reported. Now the log says why an update failed, and the next start reports a refused one to the server as a failed update, in the same form as a rollback. So the number of failed installs of a release can go up. New: `getFailedUpdate(packageHash)` tells the reason, and `clearFailedUpdate(packageHash)` lets an update come again that was not refused for its signature. ([#71])
- An update could miss files when the system froze the app for more than one hour while it unpacked, and another process of the app started in that time. It could also block a good update, and so could `clearUpdates()` during a download. Now this is a failed download, and the next check tries again. ([#79])
- `clearUpdates()` in the moment in which a download ends could leave half of the update, and the app could install it. Now one of the two waits for the other.
- An update with only the changed files was downloaded again at each check when its `hotcodepush.json` had JSON of the wrong type, for example a list instead of an object, or a number in the list of deleted files. Now it counts as a failed update and is downloaded once, as on iOS. Without the field `deletedFiles` it is installed. A file that is no JSON stays a failed download, and the next check tries again.
- After a reload without this library, an update that still waited for a restart was reported as installed. Now only the update that runs is reported. ([#44])
- A good update was blocked when the server sent only the changed files and the installed version changed during the download, for example after a rollback. The files were put on top of the wrong version. Now this is a failed download, and the next check tries again. ([#98])

### Fixed on iOS

- A failed download could remove the version to go back to. A download now goes into a folder of its own and replaces the old version only when it is complete and checked. What a broken download leaves is removed at the next start. ([#52])
- When the library restarted the app during a download, the new start could load the update again at the same time, into the same files. The second download could then fail. Now each download has its own folder. ([#52])
- With `ON_NEXT_SUSPEND` and a `minimumBackgroundDuration` of 0, a good update was blocked when the app ended in the background before the update reported ready. ([#59])
- A good update that ended twice before it reported ready was blocked. Now it starts up to five times, as long as nothing proves that it is broken. ([#60])
- New Architecture: an update that throws while its bundle loads or while React draws its first screen left an empty screen until the user closed the app. Now the version before appears in the same start, about three seconds after the error. If the app is in the background at that time, this happens after the user opens it. An update that shows something in any root view within the three seconds stays. This is also true for apps with their own fatal handler. The handler and a crash reporter still get the error, once. ([#72])
- After another fatal JavaScript error before the update reported ready, the broken update could start once more when the user closed the app. Now the next start goes back. This is for apps without their own fatal handler, see [below](#works-differently-now). ([#60], [#72])
- In an app without scenes, a broken update that started only in the background was not rolled back until the user opened the app. ([#47])
- A restart in the moment in which the answer to an update check arrives could crash the app. This is fixed for apps that use the `fetch` of React Native. An app with its own `fetch`, also the one that Expo 58 installs, still sends the check through that one. ([#51])
- A good update could be blocked for ever when the library went back to the version before during the download, and the server had sent only the changed files. Now the download fails, and the next check loads the update. ([#77])
- A refused update left its files on the disk. Now nothing stays, and what earlier versions left is removed at the next start. ([#57])
- The phone now keeps why and when an update failed, and how often: `signature_missing`, `signature_wrong`, `hash_wrong`, `not_a_package` (the content cannot be used, for example there is no bundle in it), `crashed` (rolled back after a fatal JavaScript error) or `no_start` (rolled back, it ended without a report and without such an error). Each later check that finds the same update says it in the log, and `getFailedUpdate` and `clearFailedUpdate` work as on Android. What blocks an update is the same as before. A refused update is not reported to the server on iOS yet. ([#71])
- A broken update could stay without a rollback, or a good one could be blocked, when another bundle ran than that of the installed update. This happens when the app gives React Native a bundle URL that it read once and something else reloads the app, or when the files of the update cannot be read at a start. ([#43])
- An update that still waited for the restart could be reported to the server as installed. ([#44])
- In an app with two React Native hosts, a good update was rolled back when the second host started before the update reported ready. An old `RCTBridge` that is left in the AppDelegate counts as a host too, and the log now names it. ([#46])
- The app crashed at every start when the bundle of an installed update was missing. Now the version before runs, or the bundle of the store, and the phone can load the update again. While the phone is locked, nothing is deleted. ([#84])
- The files of the running update could be deleted: the server went back to it before a waiting update had started, and then the next update was installed. If that running update itself fails after the server went back to it, the bundle of the store runs, as before. ([#86])
- An update with a file name such as `é.png` or `중요.png` was refused when the phone got only the changed files, or when the app has a public key. ([#85])
- A web page, for example the login page of a Wi-Fi network, was installed as an update, or it blocked the update in an app with a public key. Now it is an error of the connection, like every answer other than status 200, and the next check tries again. ([#87])
- An update whose zip has an empty bundle crashed at its first start. Now it is refused at the download, with the reason `not_a_package`. ([#71])
- When native code of the app called `[CodePush clearUpdates]` during a download, a good signed update could be blocked, and without a public key an update could be installed with files missing. Now this download fails, and the next check loads the update.
- The errors of a download no longer have the query of the address in them. It can contain a key, and an app can send the error to a crash reporter.
- The iOS code no longer uses the calls that React Native has announced to remove (`RCTBridge.bundleURL` and `RCTRootView.h`). It has not been built with React Native 0.90. ([#63])

### Fixed on Android and iOS

- An update check without an answer is tried again after 15 seconds, and fails after 30. Before, it had one try of 60 seconds, and `sync()` answered `SYNC_IN_PROGRESS` for that time. The first try stays open, so a slow server can still answer. When one try gets 408, 429 or a status from 500 on, the check waits for the other one. The second try does not help yet when the dead connection uses HTTP/2, or when a phone cannot reach the first address of the server. Reports keep one try and 60 seconds. ([#61])
- Android 17, app with target API level 37, update server in the local network: without the permission the check waited 60 seconds, and the error did not say why. Now it fails after 15 seconds, and the error names `ACCESS_LOCAL_NETWORK` as a possible reason. An address that starts with `10.`, or is in `100.64.0.0/10`, can also be in a VPN, which does not need the permission. Such a check keeps its second try, and the hint comes after 30 seconds. This works for an IP address and for a name that ends with `.local`. For any other name the error is the ordinary one. ([#66])
- A start without a network logged "An unknown error occurred". Now one line says that the update server was not reached and that the app goes on with the version it has. `sync()` still gives `UNKNOWN_ERROR` and fails as before. ([#70])
- An update was deleted at the next start when the server answered with a version range, such as `1.x`, and not with the version of the app. With `IMMEDIATE` the app could download it again and again. Now the update is saved with the version of the app, and its `appVersion` shows that one. Microsoft's server always answered with the version. The library trusts the server here: if your own server offers an update for `2.0.0` to an app 1.0, without `update_app_version`, the update now stays. ([#89])
- With `ON_APP_RESUME`, the check when the app comes back did not call `codePushOnBinaryVersionMismatch`, and its listener stayed when the component was gone. ([#96])
- The report of a new store version now goes to the deployment key given to `sync()`. Before, it went to the key in the configuration of the app, or nowhere when there was none. On an older native part it goes to the key of the app when there is one, as before. If a new store build has another key in its configuration, its first report now names the old key as the deployment before, so the old deployment no longer counts this phone. ([#96])
- The typings have `ignoreFailedUpdates` and `updateAppVersion`. TypeScript then refuses a `@ts-expect-error` above `ignoreFailedUpdates`, and an own declaration of `updateAppVersion` as a required field. Remove them. ([#96])

### New on Android, off by default

- **`CodePushReportErrors`**: the phone keeps the first fatal JavaScript error of an update that ends before it reports ready. Set the string resource `CodePushReportErrors` to `true`, next to `CodePushDeploymentKey`. The error goes only to your update server, in the failure report that the library sends anyway, as `failure: { reason, name, message, stack }`. It has at most 500 characters of the message and 20 lines of the stack. Without the option nothing is saved or sent. The message can hold data of the user if your app writes such data into its errors. If you turn it on, name crash data in your privacy policy, and "Crash logs" in the data safety form of Google Play. A handler of your app that is set later must call the one before it, as crash reporters do. Otherwise the report has only the reason. The same is true for an error while the bundle loads, for example a syntax error, on the New Architecture in an Expo app or with your own `ReactHostDelegate`.

### New in the native part on Android

- `setLibraryValue` and `getLibraryValue`, a small store for the JavaScript of this library. So a later version can save something without a new build for Google Play. Your app does not need it. Now the library keeps one value there: the deployment key that got the report of the store version. It is for one process of the app.

### Native libraries

- The system checks the signatures of updates. The pods JWT and Base64 (iOS) and nimbus-jose-jwt (Android) are gone. Updates that the CLI signed before still work, with the same keys. Android now refuses signatures with another algorithm than RS256, which is the only one that the CLI uses. If your own code uses one of the three libraries, add it to your app.

### Packages

- The install brings 3 packages, before it was 155, and `npm audit` shows no warning. The scripts for `react-native link` are gone, current React Native does not have this command. ([#80])
- If your app imports `code-push` itself, add it to your own `package.json`. The library no longer installs it. ([#80])

### Works differently now

- Android 11 and newer: an update that hangs without a crash starts four times before the rollback, when the user closes it each time. It can be five times, when Android does not clearly say why one of them ended. Before, it started twice. Android 10 and older do not say why an app ended, so nothing changes there: one retry. ([#60])
- Android 11 and newer: if the app has its own error handler that keeps it open after a fatal JavaScript error, Android sees no crash. A broken update then also starts four times before the rollback, when the user closes the app each time. Before, it started twice. ([#60])
- iOS: an update that hangs at its start, without an error, starts up to five times before the rollback. Before, it was two times. An update that crashes on the screen still goes back at the next start. ([#60])
- iOS, app with its own fatal handler (`RCTSetFatalHandler`, some crash reporters set one): such an app can go on after a fatal JavaScript error, so an error that does not empty the screen, for example in a timer, does not block an update. If the user leaves the app after such an error and before the first screen, two starts in a row, the next start goes back, as before. If the first screen was there, it starts up to five times. Before, it was two times. ([#60], [#72])
- iOS, app without scenes: a start in the background counts for the same limit. So a good update is rolled back too when iOS ends the app in five such starts before the update reports ready. ([#47])

### Known limit

- iOS: some broken updates still leave an empty screen until the user closes the app: one that hangs without an error (it can take five starts), one that throws after its first screen was there, and one whose error the JavaScript code of the app catches. ([#72])

## 9.1.0-beta.2

2026-12-30. Two [security fixes](#security) and bug fixes for Android, iOS and the JavaScript code, since 9.1.0-beta.1. They do not depend on the update server you use.

```sh
npm install react-native-code-push@npm:@updatetheapp/react-native-code-push@9.1.0-beta.2
```

The native code changed, so you need a new store build. An update over CodePush does not bring these fixes to your users.

### Check this first

- **Call `notifyAppReady()` or `sync()` at each start of the app.** The `codePush()` wrapper does this for you. An app that called it only after an install worked by accident. Its good updates are now rolled back. ([#17])
- **If your app calls `disallowRestart()`, `restartApp()` and `allowRestart()` at each start, it now restarts in a loop on iOS.** Before, iOS lost this restart. Android always did it. ([#23])
- **If your build has a public key for code signing, each update must be a signed zip.** Check your releases before you ship the new build, see [Security](#security).

### Security

Both problems are in 9.1.0-beta.1 and in Microsoft's 8.1.1, 8.3.1 and 9.0.1, on Android and iOS. We did not look at other versions of these two packages. Upgrade and send a new build to the stores. Installed apps stay affected until the user has the new build.

**Code signing. This affects you if your build has a public key** (`CodePushPublicKey`, or on Android one that you set with `CodePushBuilder` or the `CodePush` constructor). The library did not check the signature of every update. Whoever controls the update server or its answers could run code in your app that you did not sign. Now an update is refused if it has no valid signature for its content.

**Deleting files. This affects you with and without a key.** Whoever controls the update server or its answers could delete files of your app that do not belong to the update. Now such an update is refused before anything is deleted. ([#53] is a part of this.)

Without a public key, whoever controls the server can still run code in your app. Only signing prevents that.

**If your build has a public key, do this in this order:**

1. Check that your releases are signed zips. A release that is one JavaScript file has no signature.
2. Then ship the new store build. Every phone with this build refuses an unsigned release.

With a public key, this works differently now:

- The `package_hash` must be a SHA-256 hash in hex, with small letters. Any other text counts as a failed update.
- The hash is always checked, also without `CodePushVerifyUpdateHash`. That option does not replace a signature.
- An answer that is not an update, for example the login page of a Wi-Fi, counts as failed. On iOS, a wrong signature does too, as on Android.
- `sync()` skips a failed update on that phone from then on, also when the update is good and only one answer was wrong. `rollbackRetryOptions` does not bring it back, and the same files with the right signature do not either. A release with a change in the bundle does.
- iOS: with an empty or broken key, every update is refused and counts as failed. On Android, an empty `CodePushPublicKey` means no key.
- iOS refuses an update that contains a symbolic link. Android never creates links: it writes a small text file in its place. Put the real files into the zip.
- A refused update leaves no files on the phone.

We tried signed updates in release builds with React Native 0.89.1, on a Galaxy A02 with Android 11, an Android 10 emulator and an iPhone 17 simulator. Code signing does not work on Windows, do not rely on it there.

### Fixed on Android and iOS

- An update that waited for a restart could lose its rollback protection. If it was broken, it stayed. ([#17])
- The same happened when the app ended during an install. ([#18])
- Reports of a rollback got lost when the app ended or had no network. They are now saved until they are sent. ([#30])
- Nobody noticed when a full update had another hash than the server said. Now there is a line in the log, and an option to refuse the update, see [below](#new-option-codepushverifyupdatehash). ([#31])
- `minimumBackgroundDuration` ignored the time in the background before the install. ([#36])
- After a status report, the next check could use the wrong deployment key. ([#25])
- After one error, each later `notifyAppReady()` and `sync()` failed until the app was started again. ([#33])
- An update whose `package_hash` was empty or not usable as a folder name could delete the installed updates or other files of the app. On iOS a missing hash did this too, and `null` could crash the app. Such an update is now refused before anything is deleted or loaded. A server that always sends the hash of its CLI did not cause this. ([#53])

### Fixed on Android

- A request to the update server that got no answer never ended. Now it fails after 60 seconds. ([#21])
- A release build with Android Gradle plugin 9, minify and `shrinkResources` could crash at each start. ([#14])
- An unexpected error during a download or an install stopped the app. ([#15])
- The screen could freeze after an update, with the Old Architecture and some versions of React Native 0.77 to 0.81. ([#19])
- A dead connection during a download made `sync()` run for ever. Now it fails after 60 seconds without data. ([#21])
- An update from a server that sends no `Content-Length` was always rejected. ([#22])
- A second install kept the install mode and the delay of the first one. ([#24])
- On Android 10 and older, a good update was rolled back after a start without a screen. ([#26])
- With the Old Architecture, a restart without an activity blocked all later restarts. ([#28])
- Progress events came late, or went to a React Native instance that was gone. ([#34])
- A release build that reused the Gradle configuration cache kept the build time of the older build. The app then kept an old update. ([#41])
- A second build in the same folder kept the old `CodePushHash`. Tried with React Native 0.89.1. ([#9])
- The library also builds under its own name, `@updatetheapp/react-native-code-push`, without the alias. Tried with React Native 0.89.1. ([#12])

### Fixed on iOS

- One HTTP error or one empty answer during a download blocked that update for good. ([#20])
- A `restartApp()` during `disallowRestart()` was lost if no update was waiting. ([#23])
- The timer of an earlier `ON_NEXT_SUSPEND` install restarted the app, although a later install had another mode. ([#24])
- A `codepush.json` or `app.json` that cannot be read stopped all updates, or crashed the app at each start. ([#27])
- With the New Architecture, download progress came only at 100 %. ([#29])
- A partial write damaged the downloaded file, and a full disk could keep the download running for ever. ([#32])
- The app could crash when the answer to a report arrived during the restart. The update was then rolled back, although it was good. ([#48])
- An update with only the changed files crashed the app when its list of deleted files had the wrong format.
- The privacy manifest of the library was only in the npm package. Now it is in the app. It names the right reason for file dates (C617.1), the one for user defaults (CA92.1), and the data that goes to the update server: Device ID and Other Diagnostic Data, not linked to the user, no tracking.
- With the New Architecture, a restart now waits until the first screen has started. This is for the crash in [#16]. We could not reproduce that crash, so we cannot say yet that it is gone.

Some phones keep an update blocked that an older version of the library blocked by mistake ([#20], [#48]). To reach them, release again with a change in the bundle.

### Works differently now

**Restart and install**

- An update that is installed in the background is applied when the user comes back, if the app was away for `minimumBackgroundDuration`. With `ON_NEXT_SUSPEND` the app restarts in the background after the rest of the time. On Android, an open permission dialog does not count as background.
- `restartApp(true)` starts a waiting update also after `notifyAppReady()`. Before, it did nothing.
- The mode of the last install counts. On Android, `ON_NEXT_RESTART` after `ON_NEXT_RESUME` no longer restarts the app on resume. iOS did not do this before either.
- On iOS with the New Architecture, a restart waits for the first content, for 5 seconds at most. An app that shows nothing until the update runs waits the full 5 seconds.

**Errors**

- iOS: when the file of an update is missing on the server (404), `sync()` fails at each check. Before, it failed once and then returned `UP_TO_DATE`.
- iOS: when the files of the library are broken, all updates and the list of failed updates are removed. A bad update can then come once more and is rolled back again. Android already did this.
- An update is refused when its `package_hash` has a `/`, for example a Base64 hash. Before, iOS installed it, and Android only when the release was one file. Without a public key, every other text that can be the name of one folder still works, except the few names that the library uses itself, such as `download.zip`. If your own server sends a hash with a `/`, change it to hex or to Base64 without `/` before you upgrade. ([#53])
- Without a public key, such an update does not count as failed. `sync()` fails at each check until the server sends a usable hash. ([#53])
- Android: an update with a path outside its own folder counts as failed.

**Rollbacks**

- You can see more rollbacks in your numbers than before, because the lost reports now arrive. A report can come in a later start, and in rare cases twice.
- For `rollbackRetryOptions`, a rollback counts once, when it happens. Before, each attempt to report it counted. A broken update can be tried more often than before, up to your limit.
- Android 10 and older: an update that crashes before any screen gets up to three more starts before the rollback.
- iOS: an update that was restarted in the background gets more tries, because iOS often ends an app there.

**Smaller changes**

- After a status report, a check without a key uses the key of the app. Before, it used the key of the reported update.
- Android: without a `Content-Length`, the progress event has `totalBytes: -1`.
- iOS: when the server refuses a report, the log has only the status, not the body.

### New option: `CodePushVerifyUpdateHash`

It refuses a full update when its content does not have the hash that the server sent. It is off by default, because some servers and older versions of the CLI send another hash. Without it, the update is installed and the log has the line `The hash of the update does not match its content`. An update that contains only the changed files is always checked, as before.

iOS, in `Info.plist`:

```xml
<key>CodePushVerifyUpdateHash</key>
<true/>
```

Android, in `strings.xml`. It must be a `<string>`, a `<bool>` is not found:

```xml
<string name="CodePushVerifyUpdateHash">true</string>
```

Before you switch it on, install one release from your server and look for that line in the log. It must not be there.

A refused update counts as failed, and `sync()` skips it from then on. This also happens when the file was damaged on the way, for example when the login page of a Wi-Fi answers instead of the server. `rollbackRetryOptions` does not bring it back. A release with a change in the bundle does.

### Known limits

- Android, New Architecture: react-native-worklets in Bundle Mode fails after an update. react-native-worklets 0.10.2 and later accept the path. ([#35])
- iOS: if the app gives React Native a fixed bundle URL and something else reloads JavaScript, a waiting update can lose its rollback protection. Return `CodePush.bundleURL()` from the `bundleURL()` method of the app delegate. ([#43])
- Android and iOS: in rare cases, an update that still waits is reported as installed. ([#44])
- iOS: with two React Native hosts, the second one can roll a good update back. Start it only after the first one has called `notifyAppReady()`. ([#46])
- iOS, app without scenes: a broken update that starts only in the background is not rolled back until the user opens the app. ([#47])
- iOS: a restart in the few milliseconds in which the answer to an update check arrives can crash the app. The same is true for a request of your own app that reads its answer in that moment. ([#51])
- Android and iOS: in rare cases, a failed download removes the update to go back to. If the next update is then broken, the bundle of the store build runs. ([#52])
- Android and iOS: without a public key, the files of an update that is refused because of its hash can stay on the phone. They never run, they only take space. ([#57])
- iOS: with `ON_NEXT_SUSPEND` and a `minimumBackgroundDuration` of 0, the default, a good update can be rolled back and blocked on that phone. It happens when the app ends in the background before the update reports ready. Call `notifyAppReady()` or `sync()` at the start of the app, or set `minimumBackgroundDuration` to 3 seconds or more. ([#59])

An update that ends before it calls `notifyAppReady()` or `sync()`:

- Android and iOS: a good update that ends in two visible starts before it reports ready, no matter who ends it, is rolled back, and `sync()` ignores it from then on. Call `notifyAppReady()` or `sync()` at the start of the app, not after a login. ([#60])
- Android and iOS: an update that calls `restartApp()` before it reports ready is rolled back. With beta.1 the app crashed once at this rollback, and the next start was good. With beta.2 it did not crash on an Android 10 emulator and an iPhone 17 simulator.
- Android 10 and older: after more than three starts that end before any screen, a good update is rolled back too.
- Android: a crash handler that ends its own process with `SIGKILL` looks like a kill by the system. The broken update then starts twice.
- iOS, app with scenes (`UIApplicationSceneManifest`): a start in the background, for example by a silent push, starts the update again. After more than three such starts in a row the next one is the last try, then the update is rolled back. An update that crashes before iOS reports the app on the screen therefore starts up to five times.
- iOS without a bridge: an update that throws while its bundle loads leaves an empty screen, because React Native does not end the app. If the user leaves the app and closes it, the update starts a second time before it is rolled back.

## 9.1.0-beta.1

2026-12-29. The first version of this fork on npm, made from Microsoft's 9.0.1.

- Android and iOS: updates and the rollback work with the New Architecture.
- Android: the library compiles with React Native 0.80 and newer.
- Android and iOS: an update gets one more start when the user closed the app while it was starting. Before, it was rolled back.
- Android and iOS: the installed updates stay when an install fails because the phone has no free space.
- iOS: a `null` in the answer of the server, for example as the description, no longer crashes the app at a rollback or a failed download.
- Android: `CodePushHash` is also written when Gradle configures on demand.
- The setup pages cover the app template of React Native 0.89.

[#9]: https://github.com/updatetheapp/react-native-code-push/issues/9
[#12]: https://github.com/updatetheapp/react-native-code-push/pull/12
[#14]: https://github.com/updatetheapp/react-native-code-push/issues/14
[#15]: https://github.com/updatetheapp/react-native-code-push/issues/15
[#16]: https://github.com/updatetheapp/react-native-code-push/issues/16
[#17]: https://github.com/updatetheapp/react-native-code-push/issues/17
[#18]: https://github.com/updatetheapp/react-native-code-push/issues/18
[#19]: https://github.com/updatetheapp/react-native-code-push/issues/19
[#20]: https://github.com/updatetheapp/react-native-code-push/issues/20
[#21]: https://github.com/updatetheapp/react-native-code-push/issues/21
[#22]: https://github.com/updatetheapp/react-native-code-push/issues/22
[#23]: https://github.com/updatetheapp/react-native-code-push/issues/23
[#24]: https://github.com/updatetheapp/react-native-code-push/issues/24
[#25]: https://github.com/updatetheapp/react-native-code-push/issues/25
[#26]: https://github.com/updatetheapp/react-native-code-push/issues/26
[#27]: https://github.com/updatetheapp/react-native-code-push/issues/27
[#28]: https://github.com/updatetheapp/react-native-code-push/issues/28
[#29]: https://github.com/updatetheapp/react-native-code-push/issues/29
[#30]: https://github.com/updatetheapp/react-native-code-push/issues/30
[#31]: https://github.com/updatetheapp/react-native-code-push/issues/31
[#32]: https://github.com/updatetheapp/react-native-code-push/issues/32
[#33]: https://github.com/updatetheapp/react-native-code-push/issues/33
[#34]: https://github.com/updatetheapp/react-native-code-push/issues/34
[#35]: https://github.com/updatetheapp/react-native-code-push/issues/35
[#36]: https://github.com/updatetheapp/react-native-code-push/issues/36
[#41]: https://github.com/updatetheapp/react-native-code-push/issues/41
[#43]: https://github.com/updatetheapp/react-native-code-push/issues/43
[#44]: https://github.com/updatetheapp/react-native-code-push/issues/44
[#46]: https://github.com/updatetheapp/react-native-code-push/issues/46
[#47]: https://github.com/updatetheapp/react-native-code-push/issues/47
[#48]: https://github.com/updatetheapp/react-native-code-push/issues/48
[#51]: https://github.com/updatetheapp/react-native-code-push/issues/51
[#52]: https://github.com/updatetheapp/react-native-code-push/issues/52
[#53]: https://github.com/updatetheapp/react-native-code-push/issues/53
[#57]: https://github.com/updatetheapp/react-native-code-push/issues/57
[#59]: https://github.com/updatetheapp/react-native-code-push/issues/59
[#60]: https://github.com/updatetheapp/react-native-code-push/issues/60
[#61]: https://github.com/updatetheapp/react-native-code-push/issues/61
[#63]: https://github.com/updatetheapp/react-native-code-push/issues/63
[#65]: https://github.com/updatetheapp/react-native-code-push/issues/65
[#66]: https://github.com/updatetheapp/react-native-code-push/issues/66
[#70]: https://github.com/updatetheapp/react-native-code-push/issues/70
[#71]: https://github.com/updatetheapp/react-native-code-push/issues/71
[#72]: https://github.com/updatetheapp/react-native-code-push/issues/72
[#77]: https://github.com/updatetheapp/react-native-code-push/issues/77
[#79]: https://github.com/updatetheapp/react-native-code-push/issues/79
[#80]: https://github.com/updatetheapp/react-native-code-push/issues/80
[#84]: https://github.com/updatetheapp/react-native-code-push/issues/84
[#85]: https://github.com/updatetheapp/react-native-code-push/issues/85
[#86]: https://github.com/updatetheapp/react-native-code-push/issues/86
[#87]: https://github.com/updatetheapp/react-native-code-push/issues/87
[#88]: https://github.com/updatetheapp/react-native-code-push/issues/88
[#89]: https://github.com/updatetheapp/react-native-code-push/issues/89
[#96]: https://github.com/updatetheapp/react-native-code-push/issues/96
[#98]: https://github.com/updatetheapp/react-native-code-push/issues/98
