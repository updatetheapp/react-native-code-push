package com.microsoft.codepush.react;

import android.app.Application;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.os.Build;
import android.os.Process;
import android.os.UserManager;

import com.facebook.react.ReactInstanceManager;
import com.facebook.react.ReactPackage;
import com.facebook.react.bridge.JavaScriptModule;
import com.facebook.react.bridge.NativeModule;
import com.facebook.react.bridge.ReactApplicationContext;
import com.facebook.react.devsupport.interfaces.DevSupportManager;
import com.facebook.react.modules.debug.interfaces.DeveloperSettings;
import com.facebook.react.uimanager.ViewManager;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.lang.reflect.Method;

public class CodePush implements ReactPackage {

    private static boolean sIsRunningBinaryVersion = false;
    private static boolean sNeedToReportRollback = false;
    private static boolean sTestConfigurationFlag = false;
    private static String sAppVersion = null;

    // For the life of the process: the updates whose bundle was missing, and the ones the app restarted into.
    static final Set<String> sUpdatesWithoutBundle = Collections.synchronizedSet(new HashSet<String>());
    static final Set<String> sRestartedUpdates = Collections.synchronizedSet(new HashSet<String>());

    // The hash of the update that runs for the first time. Null when none does.
    private String mFirstRunHash = null;
    private boolean mIsStartRegistered = false;

    private String mAssetsBundleFileName;

    // Helper classes.
    private CodePushUpdateManager mUpdateManager;
    private CodePushTelemetryManager mTelemetryManager;
    private SettingsManager mSettingsManager;

    // Config properties.
    private String mDeploymentKey;
    private static String mServerUrl = "https://codepush.appcenter.ms/";

    private Context mContext;
    private final boolean mIsDebugMode;

    private static String mPublicKey;

    private static ReactInstanceHolder mReactInstanceHolder;
    private static CodePush mCurrentInstance;
    private static InterruptedStartObserver sStartObserver;

    // The update that was loading when React Native created the modules. A restart marks the next update before that,
    // and until then the JavaScript of the version before still runs.
    private static volatile String sUpdateOfModules = null;

    public CodePush(String deploymentKey, Context context) {
        this(deploymentKey, context, false);
    }

    public static String getServiceUrl() {
        return mServerUrl;
    }

    public CodePush(String deploymentKey, Context context, boolean isDebugMode) {
        mContext = context.getApplicationContext();

        mUpdateManager = new CodePushUpdateManager(context.getFilesDir().getAbsolutePath());
        mTelemetryManager = new CodePushTelemetryManager(mContext);
        mDeploymentKey = deploymentKey;
        mIsDebugMode = isDebugMode;
        mSettingsManager = new SettingsManager(mContext);

        if (sAppVersion == null) {
            try {
                PackageInfo pInfo = mContext.getPackageManager().getPackageInfo(mContext.getPackageName(), 0);
                sAppVersion = pInfo.versionName;
            } catch (PackageManager.NameNotFoundException e) {
                throw new CodePushUnknownException("Unable to get package info for " + mContext.getPackageName(), e);
            }
        }

        boolean isFirstInstance = mCurrentInstance == null;
        mCurrentInstance = this;

        String publicKeyFromStrings = getCustomPropertyFromStringsIfExist("PublicKey");
        if (publicKeyFromStrings != null) mPublicKey = publicKeyFromStrings;

        String serverUrlFromStrings = getCustomPropertyFromStringsIfExist("ServerUrl");
        if (serverUrlFromStrings != null) mServerUrl = serverUrlFromStrings;

        mUpdateManager.setVerifyUpdateHash("true".equalsIgnoreCase(getCustomPropertyFromStringsIfExist("VerifyUpdateHash")));

        clearDebugCacheIfNeeded(null);

        // The app templates of React Native 0.76 to 0.82 build a new package list, and so a new instance,
        // on each call of getReactHost(). Only the first list is used. The others must not register another
        // start of a pending update, because the update would then look broken and be rolled back.
        if (isFirstInstance) {
            if (mContext instanceof Application) {
                sStartObserver = new InterruptedStartObserver(mSettingsManager);
                ((Application) mContext).registerActivityLifecycleCallbacks(sStartObserver);
            }
            mTelemetryManager.observeErrors();
            initializeUpdateAfterRestart();
            mTelemetryManager.removeOldErrors();
            mUpdateManager.deleteLeftoversOfEarlierProcess();
        }
    }

    public CodePush(String deploymentKey, Context context, boolean isDebugMode, String serverUrl) {
        this(deploymentKey, context, isDebugMode);
        mServerUrl = serverUrl;
    }

    public CodePush(String deploymentKey, Context context, boolean isDebugMode, int publicKeyResourceDescriptor) {
        this(deploymentKey, context, isDebugMode);

        mPublicKey = getPublicKeyByResourceDescriptor(publicKeyResourceDescriptor);
    }

    public CodePush(String deploymentKey, Context context, boolean isDebugMode, String serverUrl, Integer publicKeyResourceDescriptor) {
        this(deploymentKey, context, isDebugMode);

        if (publicKeyResourceDescriptor != null) {
            mPublicKey = getPublicKeyByResourceDescriptor(publicKeyResourceDescriptor);
        }

        mServerUrl = serverUrl;
    }

    private String getPublicKeyByResourceDescriptor(int publicKeyResourceDescriptor){
        String publicKey;
        try {
            publicKey = mContext.getString(publicKeyResourceDescriptor);
        } catch (Resources.NotFoundException e) {
            throw new CodePushInvalidPublicKeyException(
                    "Unable to get public key, related resource descriptor " +
                            publicKeyResourceDescriptor +
                            " can not be found", e
            );
        }

        if (publicKey.isEmpty()) {
            throw new CodePushInvalidPublicKeyException("Specified public key is empty");
        }
        return publicKey;
    }

    private String getCustomPropertyFromStringsIfExist(String propertyName) {
        String property;
      
        String packageName = mContext.getPackageName();
        int resId = mContext.getResources().getIdentifier("CodePush" + propertyName, "string", packageName);
        
        if (resId != 0) {
            property = mContext.getString(resId);

            if (!property.isEmpty()) {
                return property;
            } else {
                CodePushUtils.log("Specified " + propertyName + " is empty");
            } 
        }

        return null;
    }

    private boolean isLiveReloadEnabled(ReactInstanceManager instanceManager) {
        // Use instanceManager for checking if we use LiveReload mode. In this case we should not remove ReactNativeDevBundle.js file
        // because we get error with trying to get this after reloading. Issue: https://github.com/microsoft/react-native-code-push/issues/1272
        if (instanceManager != null) {
            DevSupportManager devSupportManager = instanceManager.getDevSupportManager();
            if (devSupportManager != null) {
                DeveloperSettings devSettings = devSupportManager.getDevSettings();
                Method[] methods = devSettings.getClass().getMethods();
                for (Method m : methods) {
                    if (m.getName().equals("isReloadOnJSChangeEnabled")) {
                        try {
                            return (boolean) m.invoke(devSettings);
                        } catch (Exception x) {
                            return false;
                        }
                    }
                }
            }
        }

        return false;
    }

    public void clearDebugCacheIfNeeded(ReactInstanceManager instanceManager) {
        if (mIsDebugMode && mSettingsManager.isPendingUpdate(null) && !isLiveReloadEnabled(instanceManager)) {
            // This needs to be kept in sync with https://github.com/facebook/react-native/blob/master/ReactAndroid/src/main/java/com/facebook/react/devsupport/DevSupportManager.java#L78
            File cachedDevBundle = new File(mContext.getFilesDir(), "ReactNativeDevBundle.js");
            if (cachedDevBundle.exists()) {
                cachedDevBundle.delete();
            }
        }
    }

    public boolean didUpdate() {
        return mFirstRunHash != null;
    }

    String getFirstRunHash() {
        return mFirstRunHash;
    }

    public String getAppVersion() {
        return sAppVersion;
    }

    public String getAssetsBundleFileName() {
        return mAssetsBundleFileName;
    }

    public String getPublicKey() {
        return mPublicKey;
    }

    // The bundle in the app, as the base of a patch.
    InputStream openBinaryBundle() throws IOException {
        return mContext.getAssets().open(getAssetsBundleFileName());
    }

    long getBinaryResourcesModifiedTime() {
        try {
            String packageName = this.mContext.getPackageName();
            int codePushApkBuildTimeId = this.mContext.getResources().getIdentifier(CodePushConstants.CODE_PUSH_APK_BUILD_TIME_KEY, "string", packageName);
            // replace double quotes needed for correct restoration of long value from strings.xml
            // https://github.com/microsoft/cordova-plugin-code-push/issues/264
            String codePushApkBuildTime = this.mContext.getResources().getString(codePushApkBuildTimeId).replaceAll("\"","");
            return Long.parseLong(codePushApkBuildTime);
        } catch (Exception e) {
            throw new CodePushUnknownException("Error in getting binary resources modified time", e);
        }
    }

    public String getPackageFolder() {
        JSONObject codePushLocalPackage = mUpdateManager.getCurrentPackage();
        if (codePushLocalPackage == null) {
            return null;
        }
        return mUpdateManager.getPackageFolderPath(codePushLocalPackage.optString("packageHash"));
    }

    @Deprecated
    public static String getBundleUrl() {
        return getJSBundleFile();
    }

    @Deprecated
    public static String getBundleUrl(String assetsBundleFileName) {
        return getJSBundleFile(assetsBundleFileName);
    }

    public Context getContext() {
        return mContext;
    }

    public String getDeploymentKey() {
        return mDeploymentKey;
    }

    public static String getJSBundleFile() {
        return CodePush.getJSBundleFile(CodePushConstants.DEFAULT_JS_BUNDLE_NAME);
    }

    public static String getJSBundleFile(String assetsBundleFileName) {
        if (mCurrentInstance == null) {
            throw new CodePushNotInitializedException("A CodePush instance has not been created yet. Have you added it to your app's list of ReactPackages?");
        }

        return mCurrentInstance.getJSBundleFileInternal(assetsBundleFileName);
    }

    public String getJSBundleFileInternal(String assetsBundleFileName) {
        this.mAssetsBundleFileName = assetsBundleFileName;
        String binaryJsBundleUrl = CodePushConstants.ASSETS_BUNDLE_PREFIX + assetsBundleFileName;

        String packageFilePath = null;
        try {
            // At most two: the current update and the one before.
            String currentHash = mUpdateManager.getCurrentPackageHash();
            boolean isMissing = mUpdateManager.isBundleMissing(currentHash, assetsBundleFileName);
            for (int i = 0; i < 2 && isMissing; i++) {
                leaveUpdateWithoutBundle(currentHash);
                currentHash = mUpdateManager.getCurrentPackageHash();
                isMissing = mUpdateManager.isBundleMissing(currentHash, assetsBundleFileName);
            }
            if (!isMissing) {
                packageFilePath = mUpdateManager.getCurrentPackageBundlePath(this.mAssetsBundleFileName);
            }
        } catch (CodePushMalformedDataException e) {
            // We need to recover the app in case 'codepush.json' is corrupted
            CodePushUtils.log(e.getMessage());
            clearUpdates();
        }

        if (packageFilePath == null) {
            // There has not been any downloaded updates.
            CodePushUtils.logBundleUrl(binaryJsBundleUrl);
            sIsRunningBinaryVersion = true;
            return binaryJsBundleUrl;
        }

        JSONObject packageMetadata = this.mUpdateManager.getCurrentPackage();
        if (isPackageBundleLatest(packageMetadata)) {
            CodePushUtils.logBundleUrl(packageFilePath);
            sIsRunningBinaryVersion = false;
            return packageFilePath;
        } else {
            // The binary version is newer.
            this.mFirstRunHash = null;
            if (!this.mIsDebugMode || hasBinaryVersionChanged(packageMetadata)) {
                this.clearUpdates();
            }

            CodePushUtils.logBundleUrl(binaryJsBundleUrl);
            sIsRunningBinaryVersion = true;
            return binaryJsBundleUrl;
        }
    }

    // React Native stops the app when the file is not there, at each start. The update is not blocked, so the
    // phone can download it again.
    private void leaveUpdateWithoutBundle(String packageHash) {
        mFirstRunHash = null;
        if (!isStorageUnlocked()) {
            CodePushUtils.log("The bundle of the update cannot be read before the phone is unlocked.");
            return;
        }

        CodePushUtils.log("The bundle of the update " + packageHash + " is missing, going back to the version before.");
        sUpdatesWithoutBundle.add(packageHash);
        JSONObject pendingUpdate = mSettingsManager.getPendingUpdate();
        if (pendingUpdate != null && packageHash.equals(pendingUpdate.optString(CodePushConstants.PENDING_UPDATE_HASH_KEY))) {
            mSettingsManager.removePendingUpdate();
        }
        try {
            mUpdateManager.rollbackPackage(packageHash);
        } catch (CodePushUnknownException e) {
            // No free space. The folder of the update is deleted, so the version in the app runs.
            CodePushUtils.log(e);
        }
    }

    // Before the first unlock after a start of the phone, Android shows the files of the app as missing.
    boolean isStorageUnlocked() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return true;
        }
        UserManager userManager = (UserManager) mContext.getSystemService(Context.USER_SERVICE);
        return userManager == null || userManager.isUserUnlocked();
    }

    // An update that loses its bundle again and again would otherwise be downloaded and restart the app for ever.
    // After one such restart it waits for the next start of the process.
    boolean mayRestartIntoPendingUpdate() {
        if (!mSettingsManager.isPendingUpdate(null)) {
            return true;
        }
        String packageHash = mSettingsManager.getPendingUpdate().optString(CodePushConstants.PENDING_UPDATE_HASH_KEY);
        return sRestartedUpdates.add(packageHash) || !sUpdatesWithoutBundle.contains(packageHash);
    }

    public String getServerUrl() {
        return mServerUrl;
    }

    interface Restart {
        void run(String bundleFile) throws Exception;
    }

    // The update is marked as loading first, because the new JavaScript can confirm it before restart returns.
    void restartIntoUpdate(Restart restart) throws Exception {
        JSONObject waitingUpdate = mSettingsManager.isPendingUpdate(null) ? mSettingsManager.getPendingUpdate() : null;
        String firstRunHash = mFirstRunHash;

        initializeUpdateAfterRestart();
        try {
            // After the mark, because that can roll back an update that is not confirmed, and delete its files.
            restart.run(getJSBundleFileInternal(mAssetsBundleFileName));
        } catch (Exception e) {
            // Nothing restarted. Marked as loading, a good update would look broken at the next start. An update that
            // is not the current one any more lost its bundle, and must not look like one that waits.
            if (waitingUpdate != null && waitingUpdate.optString(CodePushConstants.PENDING_UPDATE_HASH_KEY)
                    .equals(mUpdateManager.getCurrentPackageHash())) {
                mSettingsManager.savePendingUpdate(waitingUpdate);
                mFirstRunHash = firstRunHash;
            }
            throw e;
        }
    }

    void initializeUpdateAfterRestart() {
        synchronized (CodePushUpdateManager.sInstallLock) {
            registerStart();
        }
    }

    private void registerStart() {
        mIsStartRegistered = true;

        // Reset the state which indicates that
        // the app was just freshly updated.
        mFirstRunHash = null;

        JSONObject pendingUpdate = mSettingsManager.getPendingUpdate();
        if (pendingUpdate != null) {
            JSONObject packageMetadata = null;

            try {
                String currentHash = mUpdateManager.getCurrentPackageHash();
                if (!pendingUpdate.optString(CodePushConstants.PENDING_UPDATE_HASH_KEY).equals(currentHash)) {
                    CodePushUtils.log("The process ended before the pending update was installed.");
                    mSettingsManager.restoreReplacedUpdate();
                    pendingUpdate = mSettingsManager.getPendingUpdate();
                    if (pendingUpdate == null
                            || !pendingUpdate.optString(CodePushConstants.PENDING_UPDATE_HASH_KEY).equals(currentHash)) {
                        mSettingsManager.removePendingUpdate();
                        return;
                    }
                }

                if (mUpdateManager.isBundleMissing(currentHash, mAssetsBundleFileName)) {
                    leaveUpdateWithoutBundle(currentHash);
                    return;
                }

                packageMetadata = mUpdateManager.getPackage(currentHash);
            } catch (CodePushMalformedDataException e) {
                // We need to recover the app in case 'codepush.json' is corrupted
                CodePushUtils.log(e);
                clearUpdates();
                return;
            }
            if (packageMetadata == null) {
                CodePushUtils.log("Skipping initializeUpdateAfterRestart(), the files of the pending update are missing");
                // An update that crashed keeps its record, and is rolled back when its files can be read again.
                if (mSettingsManager.isPendingUpdate(null)) {
                    mSettingsManager.removePendingUpdate();
                }
                return;
            }
            if (!isPackageBundleLatest(packageMetadata) && hasBinaryVersionChanged(packageMetadata)) {
                CodePushUtils.log("Skipping initializeUpdateAfterRestart(), binary version is newer");
                return;
            }

            try {
                String pendingHash = pendingUpdate.getString(CodePushConstants.PENDING_UPDATE_HASH_KEY);
                boolean updateIsLoading = pendingUpdate.getBoolean(CodePushConstants.PENDING_UPDATE_IS_LOADING_KEY);
                ProcessExit.Cause lastEnd = !updateIsLoading ? null
                        : ProcessExit.getCause(mContext, pendingUpdate.optInt(CodePushConstants.PENDING_UPDATE_PROCESS_ID_KEY));
                if (updateIsLoading && mSettingsManager.retryInterruptedUpdate(lastEnd)) {
                    CodePushUtils.log("The app was closed while the update was loading, trying the update once more.");
                    mFirstRunHash = pendingHash;
                } else if (updateIsLoading) {
                    // Pending update was initialized, but notifyApplicationReady was not called.
                    // Therefore, deduce that it is a broken update and rollback.
                    CodePushUtils.log("Update did not finish loading the last time, rolling back to a previous version.");
                    sNeedToReportRollback = true;
                    boolean hadError = mTelemetryManager.hasError(pendingHash);
                    rollbackPackage(packageMetadata, pendingHash, lastEnd == ProcessExit.Cause.CRASH || hadError
                            ? CodePushConstants.FAILED_REASON_CRASHED
                            : CodePushConstants.FAILED_REASON_NO_START);
                } else {
                    // There is in fact a new update running for the first
                    // time, so update the local state to ensure the client knows.
                    mFirstRunHash = pendingHash;

                    // Mark that we tried to initialize the new update, so that if it crashes,
                    // we will know that we need to rollback when the app next starts.
                    mSettingsManager.savePendingUpdate(pendingHash,
                            /* isLoading */true);
                    // After a restart in the running app no event of the activity comes. Without the observer
                    // no event comes at all.
                    if (sStartObserver == null || sStartObserver.isOnScreen()) {
                        mSettingsManager.setLoadingUpdateHadScreen();
                    }
                }
            } catch (JSONException e) {
                // Should not happen.
                throw new CodePushUnknownException("Unable to read pending update metadata stored in SharedPreferences", e);
            }
        }
    }

    static boolean isActivityVisible() {
        return sStartObserver != null && sStartObserver.isActivityVisible();
    }

    // Null when no update runs that still has to report ready. An update that another process of the app started has
    // nothing to do with an error in this one.
    static String getHashOfLoadingUpdate(SettingsManager settingsManager) {
        JSONObject pendingUpdate = settingsManager.getPendingUpdate();
        boolean isLoadingHere = pendingUpdate != null
                && !sIsRunningBinaryVersion
                && pendingUpdate.optBoolean(CodePushConstants.PENDING_UPDATE_IS_LOADING_KEY)
                && pendingUpdate.optInt(CodePushConstants.PENDING_UPDATE_PROCESS_ID_KEY) == Process.myPid();
        String packageHash = isLoadingHere ? pendingUpdate.optString(CodePushConstants.PENDING_UPDATE_HASH_KEY) : null;
        return packageHash != null && packageHash.equals(sUpdateOfModules) ? packageHash : null;
    }

    // Each new JavaScript gets its own modules, before it runs.
    static void onModulesCreated(SettingsManager settingsManager) {
        JSONObject pendingUpdate = settingsManager.getPendingUpdate();
        boolean isLoading = pendingUpdate != null && pendingUpdate.optBoolean(CodePushConstants.PENDING_UPDATE_IS_LOADING_KEY);
        sUpdateOfModules = isLoading ? pendingUpdate.optString(CodePushConstants.PENDING_UPDATE_HASH_KEY) : null;
    }

    static String getRunningBundleFileName() {
        CodePush instance = mCurrentInstance;
        return instance == null || instance.mAssetsBundleFileName == null ? "" : instance.mAssetsBundleFileName;
    }

    void invalidateCurrentInstance() {
        mCurrentInstance = null;
    }

    boolean isDebugMode() {
        return mIsDebugMode;
    }

    boolean isRunningBinaryVersion() {
        return sIsRunningBinaryVersion;
    }

    private boolean isPackageBundleLatest(JSONObject packageMetadata) {
        try {
            Long binaryModifiedDateDuringPackageInstall = null;
            String binaryModifiedDateDuringPackageInstallString = packageMetadata.optString(CodePushConstants.BINARY_MODIFIED_TIME_KEY, null);
            if (binaryModifiedDateDuringPackageInstallString != null) {
                binaryModifiedDateDuringPackageInstall = Long.parseLong(binaryModifiedDateDuringPackageInstallString);
            }
            String packageAppVersion = packageMetadata.optString("appVersion", null);
            long binaryResourcesModifiedTime;
            try {
                binaryResourcesModifiedTime = this.getBinaryResourcesModifiedTime();
            } catch (CodePushUnknownException e) {
                // Nobody knows if the update belongs to this version of the app, so the bundle in the app runs.
                // This comes before the first screen, and an exception here would stop the app at each start.
                CodePushUtils.log(e);
                return false;
            }
            return binaryModifiedDateDuringPackageInstall != null &&
                    binaryModifiedDateDuringPackageInstall == binaryResourcesModifiedTime &&
                    (isUsingTestConfiguration() || sAppVersion.equals(packageAppVersion));
        } catch (NumberFormatException e) {
            throw new CodePushUnknownException("Error in reading binary modified date from package metadata", e);
        }
    }

    private boolean hasBinaryVersionChanged(JSONObject packageMetadata) {
        String packageAppVersion = packageMetadata.optString("appVersion", null);
        return !sAppVersion.equals(packageAppVersion);
    }

    boolean needToReportRollback() {
        return sNeedToReportRollback;
    }

    public static void overrideAppVersion(String appVersionOverride) {
        sAppVersion = appVersionOverride;
    }

    private void rollbackPackage(JSONObject failedPackage, String failedHash, String reason) {
        mSettingsManager.saveFailedUpdate(failedPackage, reason);
        mTelemetryManager.saveUnreportedRollback(failedPackage);
        // Here and not with the report, which can come late, more than once or never.
        mSettingsManager.setLatestRollbackInfo(failedPackage.optString(CodePushConstants.PACKAGE_HASH_KEY));
        try {
            mUpdateManager.rollbackPackage(failedHash);
        } catch (CodePushUnknownException e) {
            // No free space. The broken update is deleted, so the version in the app runs.
            CodePushUtils.log(e);
        }
        mSettingsManager.removePendingUpdate();
    }

    public void setNeedToReportRollback(boolean needToReportRollback) {
        CodePush.sNeedToReportRollback = needToReportRollback;
    }

    /* The below 3 methods are used for running tests.*/
    public static boolean isUsingTestConfiguration() {
        return sTestConfigurationFlag;
    }

    public void setDeploymentKey(String deploymentKey) {
        mDeploymentKey = deploymentKey;
    }

    public static void setUsingTestConfiguration(boolean shouldUseTestConfiguration) {
        sTestConfigurationFlag = shouldUseTestConfiguration;
    }

    public void clearUpdates() {
        mUpdateManager.clearUpdates();
        mSettingsManager.removePendingUpdate();
        mSettingsManager.removeFailedUpdates();
        mTelemetryManager.removeOldErrors();
    }

    public static void setReactInstanceHolder(ReactInstanceHolder reactInstanceHolder) {
        mReactInstanceHolder = reactInstanceHolder;
    }

    static ReactInstanceManager getReactInstanceManager() {
        if (mReactInstanceHolder == null) {
            return null;
        }
        return mReactInstanceHolder.getReactInstanceManager();
    }

    @Override
    public List<NativeModule> createNativeModules(ReactApplicationContext reactApplicationContext) {
        // A later instance that React Native does use, for example after ReactNativeHost.clear().
        if (!mIsStartRegistered) {
            initializeUpdateAfterRestart();
        }
        mTelemetryManager.observeLoadingErrors(reactApplicationContext);

        CodePushNativeModule codePushModule = new CodePushNativeModule(reactApplicationContext, this, mUpdateManager, mTelemetryManager, mSettingsManager);
        CodePushDialog dialogModule = new CodePushDialog(reactApplicationContext);

        List<NativeModule> nativeModules = new ArrayList<>();
        nativeModules.add(codePushModule);
        nativeModules.add(dialogModule);
        return nativeModules;
    }

    // Deprecated in RN v0.47.
    public List<Class<? extends JavaScriptModule>> createJSModules() {
        return new ArrayList<>();
    }

    @Override
    public List<ViewManager> createViewManagers(ReactApplicationContext reactApplicationContext) {
        return new ArrayList<>();
    }
}
