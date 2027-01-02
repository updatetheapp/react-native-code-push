package com.microsoft.codepush.react;

import com.facebook.react.bridge.JavaOnlyMap;
import com.facebook.react.common.LifecycleState;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;

// The library in one process of an app of version 1.0.0. startAgain() stands for the next process.
class RunningApp {
    final File files;
    final FakeAppContext context;
    final SettingsManager settings;
    FakeReactContext reactContext;
    CodePush codePush;
    CodePushUpdateManager manager;
    CodePushNativeModule module;
    int restarts = 0;
    // False as long as nobody unlocked the phone since it started.
    boolean isStorageUnlocked = true;
    String publicKey = null;
    // Without a start of the bundle the library does not know the name.
    String bundleName = null;
    int binaryBundleReads = 0;

    RunningApp(File files) {
        this.files = files;
        context = new FakeAppContext(files);
        settings = new SettingsManager(context);
        manager = new CodePushUpdateManager(files.getPath());
        CodePush.overrideAppVersion("1.0.0");
        start();
    }

    void startAgain() {
        stop();
        start();
    }

    void stop() {
        codePush.setNeedToReportRollback(false);
        codePush.invalidateCurrentInstance();
        CodePush.sUpdatesWithoutBundle.clear();
        CodePush.sRestartedUpdates.clear();
    }

    private void start() {
        codePush = new CodePush("key", context) {
            // Each restart comes here first.
            @Override
            public void clearDebugCacheIfNeeded(com.facebook.react.ReactInstanceManager instanceManager) {
                restarts++;
            }

            boolean isStorageUnlocked() {
                return isStorageUnlocked;
            }

            @Override
            public String getPublicKey() {
                return publicKey;
            }

            @Override
            public String getAssetsBundleFileName() {
                return bundleName != null ? bundleName : super.getAssetsBundleFileName();
            }

            @Override
            InputStream openBinaryBundle() throws IOException {
                binaryBundleReads++;
                return new ByteArrayInputStream("binary".getBytes());
            }
        };
        restarts = 0;
        createModule();
    }

    void createModule() {
        createModule(LifecycleState.RESUMED);
    }

    void createModule(LifecycleState state) {
        reactContext = new FakeReactContext(context, state);
        module = new CodePushNativeModule(reactContext, codePush, manager, new CodePushTelemetryManager(context), settings);
    }

    FakePromise install(String hash, CodePushInstallMode mode, int minimumBackgroundDuration) {
        FakePromise promise = new FakePromise();
        module.installUpdate(JavaOnlyMap.of("packageHash", hash), mode.getValue(), minimumBackgroundDuration, promise.create());
        return promise;
    }

    void goToTheBackground() {
        if (reactContext.listener != null) {
            reactContext.listener.onHostPause();
        }
    }

    void comeBack() {
        if (reactContext.listener != null) {
            reactContext.listener.onHostResume();
        }
    }

    // The files that a download leaves.
    void download(String hash) throws IOException {
        write("CodePush/" + hash + "/app.json", "{\"packageHash\":\"" + hash + "\",\"label\":\"" + hash
                + "\",\"deploymentKey\":\"key\",\"appVersion\":\"1.0.0\",\"binaryModifiedTime\":\"1\"}");
        write("CodePush/" + hash + "/index.android.bundle", hash);
    }

    void write(String path, String content) throws IOException {
        File file = new File(files, path);
        file.getParentFile().mkdirs();
        Files.write(file.toPath(), content.getBytes());
    }
}
