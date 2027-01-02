package com.microsoft.codepush.react;

import android.app.Activity;
import android.content.SharedPreferences;
import android.os.AsyncTask;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Choreographer;

import com.facebook.react.ReactApplication;
import com.facebook.react.ReactHost;
import com.facebook.react.ReactInstanceManager;
import com.facebook.react.bridge.Arguments;
import com.facebook.react.bridge.JSBundleLoader;
import com.facebook.react.bridge.LifecycleEventListener;
import com.facebook.react.bridge.Promise;
import com.facebook.react.bridge.ReactApplicationContext;
import com.facebook.react.bridge.ReactContextBaseJavaModule;
import com.facebook.react.bridge.ReactMethod;
import com.facebook.react.bridge.ReadableArray;
import com.facebook.react.bridge.ReadableMap;
import com.facebook.react.bridge.WritableMap;
import com.facebook.react.common.LifecycleState;
import com.facebook.react.modules.core.DeviceEventManagerModule;
import com.facebook.react.modules.core.ReactChoreographer;

import org.json.JSONObject;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

public class CodePushNativeModule extends ReactContextBaseJavaModule {
    private String mBinaryContentsHash = null;
    private String mClientUniqueId = null;
    // Null while the app is in the foreground.
    private volatile Date mLastPausedDate = null;
    private final Handler mAppSuspendHandler = new Handler(Looper.getMainLooper());
    private final Runnable mLoadBundleOnSuspend = this::loadBundleOnSuspend;
    // From the start of the module, so that an install in the background knows since when the app is there.
    private final LifecycleEventListener mLifecycleEventListener = new LifecycleEventListener() {
        @Override
        public void onHostResume() {
            CodePushNativeModule.this.onHostResume();
        }

        @Override
        public void onHostPause() {
            mLastPausedDate = new Date();
            scheduleRestartInBackground(0);
        }

        @Override
        public void onHostDestroy() {
        }
    };
    // Of the last install. The background task of an install writes them, the activity events read them.
    private volatile int mInstallMode = CodePushInstallMode.ON_NEXT_RESTART.getValue();
    private volatile int mMinimumBackgroundDuration = 0;

    private CodePush mCodePush;
    private SettingsManager mSettingsManager;
    private CodePushTelemetryManager mTelemetryManager;
    private CodePushUpdateManager mUpdateManager;

    private volatile boolean mIsInvalidated = false;
    // Null until an update check needs it.
    private volatile SecondTry mSecondTry = null;

    private  boolean _allowed = true;
    private  boolean _restartInProgress = false;
    // The old bundle still runs, while the main thread marks the update as loading.
    private volatile boolean _isStartingPendingUpdate = false;
    private  ArrayList<Boolean> _restartQueue = new ArrayList<>();

    public CodePushNativeModule(ReactApplicationContext reactContext, CodePush codePush, CodePushUpdateManager codePushUpdateManager, CodePushTelemetryManager codePushTelemetryManager, SettingsManager settingsManager) {
        super(reactContext);

        mCodePush = codePush;
        mSettingsManager = settingsManager;
        mTelemetryManager = codePushTelemetryManager;
        mUpdateManager = codePushUpdateManager;

        CodePush.onModulesCreated(mSettingsManager);

        // A start without a screen, for example by a push message. At a normal start the first screen clears this.
        if (reactContext.getLifecycleState() != LifecycleState.RESUMED) {
            mLastPausedDate = new Date();
        }
        reactContext.addLifecycleEventListener(mLifecycleEventListener);

        // Initialize module state while we have a reference to the current context.
        mBinaryContentsHash = CodePushUpdateUtils.getHashForBinaryContents(mCodePush.getContext(), mCodePush.isDebugMode());

        SharedPreferences preferences = codePush.getContext().getSharedPreferences(CodePushConstants.CODE_PUSH_PREFERENCES, 0);
        mClientUniqueId = preferences.getString(CodePushConstants.CLIENT_UNIQUE_ID_KEY, null);
        if (mClientUniqueId == null) {
            mClientUniqueId = UUID.randomUUID().toString();
            preferences.edit().putString(CodePushConstants.CLIENT_UNIQUE_ID_KEY, mClientUniqueId).apply();
        }
    }

    @Override
    public Map<String, Object> getConstants() {
        final Map<String, Object> constants = new HashMap<>();

        constants.put("codePushInstallModeImmediate", CodePushInstallMode.IMMEDIATE.getValue());
        constants.put("codePushInstallModeOnNextRestart", CodePushInstallMode.ON_NEXT_RESTART.getValue());
        constants.put("codePushInstallModeOnNextResume", CodePushInstallMode.ON_NEXT_RESUME.getValue());
        constants.put("codePushInstallModeOnNextSuspend", CodePushInstallMode.ON_NEXT_SUSPEND.getValue());

        constants.put("codePushUpdateStateRunning", CodePushUpdateState.RUNNING.getValue());
        constants.put("codePushUpdateStatePending", CodePushUpdateState.PENDING.getValue());
        constants.put("codePushUpdateStateLatest", CodePushUpdateState.LATEST.getValue());

        return constants;
    }

    // The React instance of this module is gone, for example after a reload.
    @Override
    public void invalidate() {
        mIsInvalidated = true;
        getReactApplicationContext().removeLifecycleEventListener(mLifecycleEventListener);
        mAppSuspendHandler.removeCallbacks(mLoadBundleOnSuspend);
        cancelSecondTries();
        super.invalidate();
    }

    @Override
    public String getName() {
        return "CodePush";
    }

    private void loadBundleLegacy() {
        final Activity currentActivity = getReactApplicationContext().getCurrentActivity();
        if (currentActivity == null) {
            // The currentActivity can be null if it is backgrounded / destroyed, so we simply
            // no-op to prevent any null pointer exceptions.
            _restartInProgress = false;
            _isStartingPendingUpdate = false;
            return;
        }
        mCodePush.invalidateCurrentInstance();

        currentActivity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                currentActivity.recreate();
            }
        });
    }

    private JSBundleLoader createJSBundleLoader(String jsBundleFile) {
        if (jsBundleFile.toLowerCase().startsWith("assets://")) {
            return JSBundleLoader.createAssetLoader(mCodePush.getContext(), jsBundleFile, false);
        }
        return JSBundleLoader.createFileLoader(jsBundleFile);
    }

    // Use reflection to find and set the appropriate fields on ReactInstanceManager. See #556 for a proposal for a less brittle way
    // to approach this.
    private void setJSBundle(ReactInstanceManager instanceManager, String latestJSBundleFile) throws IllegalAccessException {
        try {
            JSBundleLoader latestJSBundleLoader = createJSBundleLoader(latestJSBundleFile);

            Field bundleLoaderField = instanceManager.getClass().getDeclaredField("mBundleLoader");
            bundleLoaderField.setAccessible(true);
            bundleLoaderField.set(instanceManager, latestJSBundleLoader);
        } catch (Exception e) {
            CodePushUtils.log("Unable to set JSBundle - CodePush may not support this version of React Native");
            throw new IllegalAccessException("Could not setJSBundle");
        }
    }

    // The New Architecture without a bridge has no ReactInstanceManager. The ReactHost asks its
    // delegate for the bundle loader on each reload. No public API replaces that loader in a release
    // build: ReactHost.setBundleSource (React Native 0.83 and up) only has an effect with the
    // developer support of a debug build. So the field of the default delegate is set by reflection.
    private void setJSBundle(ReactHost reactHost, String latestJSBundleFile) throws NoSuchFieldException, IllegalAccessException {
        // The second name is the one up to React Native 0.80.
        Object delegate = findField(reactHost.getClass(), "reactHostDelegate", "mReactHostDelegate").get(reactHost);
        // The second name is the one of the Expo delegate.
        findField(delegate.getClass(), "jsBundleLoader", "_jsBundleLoader").set(delegate, createJSBundleLoader(latestJSBundleFile));
    }

    static Field findField(Class<?> owner, String name, String otherName) throws NoSuchFieldException {
        Field field;
        try {
            field = owner.getDeclaredField(name);
        } catch (NoSuchFieldException e) {
            field = owner.getDeclaredField(otherName);
        }
        field.setAccessible(true);
        return field;
    }

    private void loadBundleBridgeless() {
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    ReactApplication reactApplication = (ReactApplication) mCodePush.getContext();
                    ReactHost reactHost = reactApplication.getReactHost();
                    mCodePush.restartIntoUpdate(bundleFile -> {
                        setJSBundle(reactHost, bundleFile);
                        reactHost.reload("react-native-code-push: Restart");
                    });
                } catch (Exception e) {
                    // The update stays pending and loads when the app process starts the next time.
                    CodePushUtils.log("Failed to load the bundle, it loads at the next start of the app. " + e);
                    _isStartingPendingUpdate = false;
                    _restartInProgress = false;
                }
            }
        });
    }

    private void loadBundle() {
        // The update starts now, so going to the background must not restart the app again.
        mInstallMode = CodePushInstallMode.ON_NEXT_RESTART.getValue();

        // Known only at runtime: the same build of this library runs with both architectures.
        if (getReactApplicationContext().isBridgeless()) {
            mCodePush.clearDebugCacheIfNeeded(null);
            loadBundleBridgeless();
            return;
        }

        try {
            mCodePush.clearDebugCacheIfNeeded(resolveInstanceManager());
        } catch(Exception e) {
            // If we got error in out reflection we should clear debug cache anyway.
            mCodePush.clearDebugCacheIfNeeded(null);
        }

        try {
            // #1) Get the ReactInstanceManager instance, which is what includes the
            //     logic to reload the current React context.
            final ReactInstanceManager instanceManager = resolveInstanceManager();
            if (instanceManager == null) {
                // Nothing restarts, so the next request must not wait for this one.
                _restartInProgress = false;
                _isStartingPendingUpdate = false;
                return;
            }

            // #2) Update the locally stored JS bundle file path and recreate the context, on the UI thread
            //     (which RN enforces)
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    try {
                        mCodePush.restartIntoUpdate(bundleFile -> {
                            setJSBundle(instanceManager, bundleFile);
                            instanceManager.recreateReactContextInBackground();
                            PaperRootViews.clear(instanceManager);
                        });
                    } catch (Exception e) {
                        // The reflection or the recreation failed
                        // so just simply fallback to restarting the Activity (if it exists)
                        CodePushUtils.log("Failed to load the bundle, falling back to restarting the Activity (if it exists). " + e.getMessage());
                        loadBundleLegacy();
                    }
                }
            });

        } catch (Exception e) {
            // Our reflection logic failed somewhere
            // so fall back to restarting the Activity (if it exists)
            CodePushUtils.log("Failed to load the bundle, falling back to restarting the Activity (if it exists). " + e.getMessage());
            loadBundleLegacy();
        }
    }

    private void onHostResume() {
        mAppSuspendHandler.removeCallbacks(mLoadBundleOnSuspend);
        // This event also comes when the listener is added while the app is in the foreground.
        Date lastPausedDate = mLastPausedDate;
        mLastPausedDate = null;
        if (lastPausedDate == null || mInstallMode == CodePushInstallMode.ON_NEXT_RESTART.getValue()) {
            return;
        }

        long durationInBackground = (new Date().getTime() - lastPausedDate.getTime()) / 1000;
        if (mInstallMode == CodePushInstallMode.IMMEDIATE.getValue()
                || durationInBackground >= mMinimumBackgroundDuration) {
            CodePushUtils.log("Loading bundle on resume");
            restartAppInternal(false);
        }
    }

    // Called when the app goes to the background and after an install, which can also happen there.
    private void scheduleRestartInBackground(long durationInBackground) {
        if (mInstallMode != CodePushInstallMode.ON_NEXT_SUSPEND.getValue()
                || !mSettingsManager.isPendingUpdate(null)) {
            return;
        }

        mAppSuspendHandler.removeCallbacks(mLoadBundleOnSuspend);
        mAppSuspendHandler.postDelayed(mLoadBundleOnSuspend,
                Math.max(0, mMinimumBackgroundDuration * 1000L - durationInBackground));
    }

    private void loadBundleOnSuspend() {
        // The user came back, or a later install has another mode. Or the app reloaded while this module still
        // installed an update.
        if (mIsInvalidated || mLastPausedDate == null || mInstallMode != CodePushInstallMode.ON_NEXT_SUSPEND.getValue()) {
            return;
        }
        CodePushUtils.log("Loading bundle on suspend");
        restartAppInternal(false);
    }

    // Use reflection to find the ReactInstanceManager. See #556 for a proposal for a less brittle way to approach this.
    private ReactInstanceManager resolveInstanceManager() throws NoSuchFieldException, IllegalAccessException {
        ReactInstanceManager instanceManager = CodePush.getReactInstanceManager();
        if (instanceManager != null) {
            return instanceManager;
        }

        final Activity currentActivity = getReactApplicationContext().getCurrentActivity();
        if (currentActivity == null) {
            return null;
        }

        ReactApplication reactApplication = (ReactApplication) currentActivity.getApplication();
        instanceManager = reactApplication.getReactNativeHost().getReactInstanceManager();

        return instanceManager;
    }

    private void restartAppInternal(boolean onlyIfUpdateIsPending) {
        if (this._restartInProgress) {
            CodePushUtils.log("Restart request queued until the current restart is completed");
            this._restartQueue.add(onlyIfUpdateIsPending);
            return;
        } else if (!this._allowed) {
            CodePushUtils.log("Restart request queued until restarts are re-allowed");
            this._restartQueue.add(onlyIfUpdateIsPending);
            return;
        }

        if (!mCodePush.mayRestartIntoPendingUpdate()) {
            CodePushUtils.log("The bundle of the update was missing after a restart, so the update waits for the next start of the app.");
            return;
        }

        this._restartInProgress = true;
        if (!onlyIfUpdateIsPending || mSettingsManager.isPendingUpdate(null)) {
            // From here on the old bundle cannot confirm the update that starts now.
            _isStartingPendingUpdate = mSettingsManager.isPendingUpdate(null);
            loadBundle();
            CodePushUtils.log("Restarting app");
            return;
        }

        this._restartInProgress = false;
        if (this._restartQueue.size() > 0) {
            boolean buf = this._restartQueue.get(0);
            this._restartQueue.remove(0);
            this.restartAppInternal(buf);
        }
    }

    @ReactMethod
    public void allow(Promise promise) {
        CodePushUtils.log("Re-allowing restarts");
        this._allowed = true;

        if (_restartQueue.size() > 0) {
            CodePushUtils.log("Executing pending restart");
            boolean buf = this._restartQueue.get(0);
            this._restartQueue.remove(0);
            this.restartAppInternal(buf);
        }

        promise.resolve(null);
        return;
    }

    @ReactMethod
    public void clearPendingRestart(Promise promise) {
        this._restartQueue.clear();
        promise.resolve(null);
        return;
    }

    @ReactMethod
    public void disallow(Promise promise) {
        CodePushUtils.log("Disallowing restarts");
        this._allowed = false;
        promise.resolve(null);
        return;
    }

    @ReactMethod
    public void restartApp(boolean onlyIfUpdateIsPending, Promise promise) {
        try {
            restartAppInternal(onlyIfUpdateIsPending);
            promise.resolve(null);
        } catch(CodePushUnknownException e) {
            CodePushUtils.log(e);
            promise.reject(e);
        }
    }

    private void emitDownloadProgress(DownloadProgress downloadProgress) {
        // The download goes on without its React instance, but nobody listens.
        if (mIsInvalidated) {
            return;
        }
        getReactApplicationContext()
                .getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter.class)
                .emit(CodePushConstants.DOWNLOAD_PROGRESS_EVENT_NAME, downloadProgress.createWritableMap());
    }

    @ReactMethod
    public void downloadUpdate(final ReadableMap updatePackage, final boolean notifyProgress, final Promise promise) {
        AsyncTask<Void, Void, Void> asyncTask = new AsyncTask<Void, Void, Void>() {
            @Override
            protected Void doInBackground(Void... params) {
                try {
                    JSONObject mutableUpdatePackage = CodePushUtils.convertReadableToJsonObject(updatePackage);
                    CodePushUtils.setJSONValueForKey(mutableUpdatePackage, CodePushConstants.BINARY_MODIFIED_TIME_KEY, "" + mCodePush.getBinaryResourcesModifiedTime());
                    mUpdateManager.downloadPackage(mutableUpdatePackage, mCodePush.getAssetsBundleFileName(), new DownloadProgressCallback() {
                        private boolean hasScheduledNextFrame = false;
                        private volatile DownloadProgress latestDownloadProgress = null;
                        private final DownloadProgressEventDispatcher dispatcher =
                                new DownloadProgressEventDispatcher(CodePushNativeModule.this::emitDownloadProgress);

                        @Override
                        public void call(DownloadProgress downloadProgress) {
                            if (!notifyProgress) {
                                return;
                            }

                            latestDownloadProgress = downloadProgress;
                            // If the download is completed, synchronously send the last event.
                            if (downloadProgress.isCompleted()) {
                                dispatcher.dispatch(downloadProgress);
                                return;
                            }

                            if (hasScheduledNextFrame) {
                                return;
                            }

                            hasScheduledNextFrame = true;
                            getReactApplicationContext().runOnUiQueueThread(new Runnable() {
                                @Override
                                public void run() {
                                    ReactChoreographer.getInstance().postFrameCallback(ReactChoreographer.CallbackType.TIMERS_EVENTS, new Choreographer.FrameCallback() {
                                        @Override
                                        public void doFrame(long frameTimeNanos) {
                                            dispatcher.dispatch(latestDownloadProgress);
                                            hasScheduledNextFrame = false;
                                        }
                                    });
                                }
                            });
                        }
                    }, mCodePush.getPublicKey());

                    JSONObject newPackage = mUpdateManager.getPackage(CodePushUtils.tryGetString(updatePackage, CodePushConstants.PACKAGE_HASH_KEY));
                    promise.resolve(CodePushUtils.convertJsonObjectToWritable(newPackage));
                } catch (CodePushInvalidUpdateException e) {
                    CodePushUtils.log(e);
                    JSONObject refusedPackage = CodePushUtils.convertReadableToJsonObject(updatePackage);
                    if (mSettingsManager.saveFailedUpdate(refusedPackage, e.getReason())) {
                        // The next start reports it like a rollback, the only failure that the servers know.
                        mTelemetryManager.saveUnreportedRollback(refusedPackage);
                    }
                    promise.reject(e);
                } catch (Exception e) {
                    // Not only the known types: an exception that leaves this task stops the app.
                    CodePushUtils.log(e);
                    promise.reject(e);
                }

                return null;
            }
        };

        asyncTask.executeOnExecutor(AsyncTask.THREAD_POOL_EXECUTOR);
    }

    @ReactMethod
    public void getConfiguration(Promise promise) {
        try {
            WritableMap configMap =  Arguments.createMap();
            configMap.putString("appVersion", mCodePush.getAppVersion());
            configMap.putString("clientUniqueId", mClientUniqueId);
            configMap.putString("deploymentKey", mCodePush.getDeploymentKey());
            configMap.putString("serverUrl", mCodePush.getServerUrl());

            // The binary hash may be null in debug builds
            if (mBinaryContentsHash != null) {
                configMap.putString(CodePushConstants.PACKAGE_HASH_KEY, mBinaryContentsHash);
            }

            promise.resolve(configMap);
        } catch(CodePushUnknownException e) {
            CodePushUtils.log(e);
            promise.reject(e);
        }
    }

    @ReactMethod
    public void getUpdateMetadata(final int updateState, final Promise promise) {
        AsyncTask<Void, Void, Void> asyncTask = new AsyncTask<Void, Void, Void>() {
            @Override
            protected Void doInBackground(Void... params) {
                try {
                    JSONObject currentPackage = mUpdateManager.getCurrentPackage();

                    if (currentPackage == null) {
                        promise.resolve(null);
                        return null;
                    }

                    Boolean currentUpdateIsPending = false;

                    if (currentPackage.has(CodePushConstants.PACKAGE_HASH_KEY)) {
                        String currentHash = currentPackage.optString(CodePushConstants.PACKAGE_HASH_KEY, null);
                        currentUpdateIsPending = mSettingsManager.isPendingUpdate(currentHash)
                                && !mSettingsManager.isConfirmedBeforeLoading();
                    }

                    if (updateState == CodePushUpdateState.PENDING.getValue() && !currentUpdateIsPending) {
                        // The caller wanted a pending update
                        // but there isn't currently one.
                        promise.resolve(null);
                    } else if (updateState == CodePushUpdateState.RUNNING.getValue() && currentUpdateIsPending) {
                        // The caller wants the running update, but the current
                        // one is pending, so we need to grab the previous.
                        JSONObject previousPackage = mUpdateManager.getPreviousPackage();

                        if (previousPackage == null) {
                            promise.resolve(null);
                            return null;
                        }

                        promise.resolve(CodePushUtils.convertJsonObjectToWritable(previousPackage));
                    } else {
                        // The current package satisfies the request:
                        // 1) Caller wanted a pending, and there is a pending update
                        // 2) Caller wanted the running update, and there isn't a pending
                        // 3) Caller wants the latest update, regardless if it's pending or not
                        if (mCodePush.isRunningBinaryVersion()) {
                            // This only matters in Debug builds. Since we do not clear "outdated" updates,
                            // we need to indicate to the JS side that somehow we have a current update on
                            // disk that is not actually running.
                            CodePushUtils.setJSONValueForKey(currentPackage, "_isDebugOnly", true);
                        }

                        // Enable differentiating pending vs. non-pending updates
                        CodePushUtils.setJSONValueForKey(currentPackage, "isPending", currentUpdateIsPending);
                        promise.resolve(CodePushUtils.convertJsonObjectToWritable(currentPackage));
                    }
                } catch (CodePushMalformedDataException e) {
                    // We need to recover the app in case 'codepush.json' is corrupted
                    CodePushUtils.log(e.getMessage());
                    clearUpdates();
                    promise.resolve(null);
                } catch (Exception e) {
                    // Not only the known types: an exception that leaves this task stops the app.
                    CodePushUtils.log(e);
                    promise.reject(e);
                }

                return null;
            }
        };

        asyncTask.executeOnExecutor(AsyncTask.THREAD_POOL_EXECUTOR);
    }

    // Null when there is nothing to report.
    private WritableMap getReportOfRunningVersion() {
        String firstRunHash = mCodePush.getFirstRunHash();
        if (firstRunHash != null) {
            // Not the current package, because the next update can be installed already.
            JSONObject runningPackage = mUpdateManager.getPackage(firstRunHash);
            return runningPackage == null
                    ? null
                    : mTelemetryManager.getUpdateReport(CodePushUtils.convertJsonObjectToWritable(runningPackage));
        }
        if (mCodePush.isRunningBinaryVersion()) {
            return mTelemetryManager.getBinaryUpdateReport(mCodePush.getAppVersion());
        }
        return mTelemetryManager.getRetryStatusReport();
    }

    @ReactMethod
    public void getNewStatusReport(final Promise promise) {
        AsyncTask<Void, Void, Void> asyncTask = new AsyncTask<Void, Void, Void>() {
            @Override
            protected Void doInBackground(Void... params) {
                try {
                    // The report of a first run exists only in this process, so it comes before an older rollback.
                    boolean isRollbackFirst = mCodePush.needToReportRollback()
                            || (!mCodePush.didUpdate() && !mTelemetryManager.didLastRollbackReportFail());
                    mCodePush.setNeedToReportRollback(false);

                    WritableMap statusReport = isRollbackFirst ? mTelemetryManager.getNextRollbackReport() : null;
                    if (statusReport == null) {
                        statusReport = getReportOfRunningVersion();
                    }
                    if (statusReport == null) {
                        statusReport = mTelemetryManager.getNextRollbackReport();
                    }
                    promise.resolve(statusReport == null ? "" : statusReport);
                } catch (Exception e) {
                    // Not only the known types: an exception that leaves this task stops the app.
                    CodePushUtils.log(e);
                    promise.reject(e);
                }
                return null;
            }
        };

        asyncTask.executeOnExecutor(AsyncTask.THREAD_POOL_EXECUTOR);
    }

    @ReactMethod
    public void installUpdate(final ReadableMap updatePackage, final int installMode, final int minimumBackgroundDuration, final Promise promise) {
        AsyncTask<Void, Void, Void> asyncTask = new AsyncTask<Void, Void, Void>() {
            @Override
            protected Void doInBackground(Void... params) {
                try {
                    String pendingHash = CodePushUtils.tryGetString(updatePackage, CodePushConstants.PACKAGE_HASH_KEY);
                    if (pendingHash == null) {
                        throw new CodePushUnknownException("Update package to be installed has no hash.");
                    }

                    synchronized (CodePushUpdateManager.sInstallLock) {
                        boolean removePendingUpdate = mSettingsManager.isPendingUpdate(null);
                        mSettingsManager.savePendingUpdateBeforeInstall(pendingHash);
                        try {
                            mUpdateManager.installPackage(CodePushUtils.convertReadableToJsonObject(updatePackage), removePendingUpdate);
                        } catch (RuntimeException e) {
                            mSettingsManager.restoreReplacedUpdate();
                            throw e;
                        }
                    }
                    mTelemetryManager.removeOldErrors();

                    // The listener of the module reads them.
                    CodePushNativeModule.this.mMinimumBackgroundDuration = minimumBackgroundDuration;
                    CodePushNativeModule.this.mInstallMode = installMode;

                    if (CodePush.isActivityVisible()) {
                        // Paused by a dialog. The update waits until the user really leaves the app.
                        mLastPausedDate = null;
                    }
                    Date lastPausedDate = mLastPausedDate;
                    if (lastPausedDate != null) {
                        scheduleRestartInBackground(new Date().getTime() - lastPausedDate.getTime());
                    }

                    promise.resolve("");
                } catch (Exception e) {
                    // Not only the known types: an exception that leaves this task stops the app.
                    CodePushUtils.log(e);
                    promise.reject(e);
                }

                return null;
            }
        };

        asyncTask.executeOnExecutor(AsyncTask.THREAD_POOL_EXECUTOR);
    }

    @ReactMethod
    public void isFailedUpdate(String packageHash, Promise promise) {
        try {
            boolean isFailed = mSettingsManager.isFailedHash(packageHash);
            if (isFailed) {
                CodePushUtils.log(SettingsManager.describeFailure(mSettingsManager.getFailedUpdate(packageHash)));
            }
            promise.resolve(isFailed);
        } catch (CodePushUnknownException e) {
            CodePushUtils.log(e);
            promise.reject(e);
        }
    }

    // JavaScript of a later version can need it, without a new store build.
    @ReactMethod
    public void getFailedUpdate(String packageHash, Promise promise) {
        JSONObject failedPackage = mSettingsManager.getFailedUpdate(packageHash);
        if (failedPackage == null) {
            promise.resolve(null);
            return;
        }

        // An older version of the library saved only the update.
        WritableMap failure = Arguments.createMap();
        failure.putString("reason", failedPackage.optString(CodePushConstants.FAILED_REASON_KEY, null));
        if (failedPackage.has(CodePushConstants.FAILED_TIME_KEY)) {
            failure.putDouble("time", failedPackage.optLong(CodePushConstants.FAILED_TIME_KEY));
        } else {
            failure.putNull("time");
        }
        failure.putInt("count", failedPackage.optInt(CodePushConstants.FAILED_COUNT_KEY, 1));
        promise.resolve(failure);
    }

    // The update can come again. False when it is not on the list, or was refused for its signature.
    @ReactMethod
    public void clearFailedUpdate(String packageHash, Promise promise) {
        promise.resolve(mSettingsManager.clearFailedUpdate(packageHash));
    }

    // A small store for the JavaScript of the library, which a later version can use without new native code. Native
    // code never reads these values. JavaScript must check that this method and the next one exist.
    @ReactMethod
    public void setLibraryValue(String key, String value, Promise promise) {
        promise.resolve(mSettingsManager.setLibraryValue(key, value));
    }

    @ReactMethod
    public void getLibraryValue(String key, Promise promise) {
        promise.resolve(mSettingsManager.getLibraryValue(key));
    }

    @ReactMethod
    public void getLatestRollbackInfo(Promise promise) {
        try {
            JSONObject latestRollbackInfo = mSettingsManager.getLatestRollbackInfo();
            if (latestRollbackInfo != null) {
                promise.resolve(CodePushUtils.convertJsonObjectToWritable(latestRollbackInfo));
            } else {
                promise.resolve(null);
            }
        } catch (CodePushUnknownException e) {
            CodePushUtils.log(e);
            promise.reject(e);
        }
    }

    @ReactMethod
    public void setLatestRollbackInfo(String packageHash, Promise promise) {
        try {
            // JavaScript calls this for each attempt to report a rollback. A saved one is counted already.
            if (!mTelemetryManager.isUnreportedRollback(packageHash)) {
                mSettingsManager.setLatestRollbackInfo(packageHash);
            }
            promise.resolve(null);
        } catch (CodePushUnknownException e) {
            CodePushUtils.log(e);
            promise.reject(e);
        }
    }

    @ReactMethod
    public void isFirstRun(String packageHash, Promise promise) {
        try {
            boolean isFirstRun = mCodePush.didUpdate()
                    && packageHash != null
                    && packageHash.length() > 0
                    && packageHash.equals(mUpdateManager.getCurrentPackageHash());
            promise.resolve(isFirstRun);
        } catch(CodePushUnknownException e) {
            CodePushUtils.log(e);
            promise.reject(e);
        }
    }

    @ReactMethod
    public void notifyApplicationReady(Promise promise) {
        try {
            if (!_isStartingPendingUpdate) {
                mSettingsManager.confirmLoadingUpdate();
                mTelemetryManager.removeOldErrors();
            }
            promise.resolve("");
        } catch(CodePushUnknownException e) {
            CodePushUtils.log(e);
            promise.reject(e);
        }
    }

    @ReactMethod
    public void recordStatusReported(ReadableMap statusReport) {
        try {
            mTelemetryManager.recordStatusReported(statusReport);
        } catch(CodePushUnknownException e) {
            CodePushUtils.log(e);
        }
    }

    @ReactMethod
    public void saveStatusReportForRetry(ReadableMap statusReport) {
        try {
            mTelemetryManager.saveStatusReportForRetry(statusReport);
        } catch(CodePushUnknownException e) {
            CodePushUtils.log(e);
        }
    }

    @ReactMethod
    // Replaces the current bundle with the one downloaded from removeBundleUrl.
    // It is only to be used during tests. No-ops if the test configuration flag is not set.
    public void downloadAndReplaceCurrentBundle(String remoteBundleUrl) {
        try {
            if (mCodePush.isUsingTestConfiguration()) {
                try {
                    mUpdateManager.downloadAndReplaceCurrentBundle(remoteBundleUrl, mCodePush.getAssetsBundleFileName());
                } catch (IOException e) {
                    throw new CodePushUnknownException("Unable to replace current bundle", e);
                }
            }
        } catch(CodePushUnknownException e) {
            CodePushUtils.log(e);
        }
    }

    /**
     * This method clears CodePush's downloaded updates.
     * It is needed to switch to a different deployment if the current deployment is more recent.
     * Note: we don’t recommend to use this method in scenarios other than that (CodePush will call
     * this method automatically when needed in other cases) as it could lead to unpredictable
     * behavior.
     */
    @ReactMethod
    public void clearUpdates() {
        CodePushUtils.log("Clearing updates.");
        mCodePush.clearUpdates();
    }

    @ReactMethod
    public void sendSecondTry(int id, String url, ReadableArray headers, Promise promise) {
        if (mSecondTry == null) {
            mSecondTry = new SecondTry(getReactApplicationContext());
        }
        mSecondTry.send(id, url, headers, promise);
    }

    @ReactMethod
    public void cancelSecondTry(int id) {
        if (mSecondTry != null) {
            mSecondTry.cancel(id);
        }
    }

    private void cancelSecondTries() {
        if (mSecondTry != null) {
            mSecondTry.cancelAll();
        }
    }

    @ReactMethod
    public void addListener(String eventName) {
        // Set up any upstream listeners or background tasks as necessary
    }

    @ReactMethod
    public void removeListeners(Integer count) {
        // Remove upstream listeners, stop unnecessary background tasks
    }
}
