package com.microsoft.codepush.react;

public class CodePushConstants {
    public static final String ASSETS_BUNDLE_PREFIX = "assets://";
    public static final String BINARY_MODIFIED_TIME_KEY = "binaryModifiedTime";
    public static final String CODE_PUSH_FOLDER_PREFIX = "CodePush";
    public static final String CODE_PUSH_HASH_FILE_NAME = "CodePushHash";
    public static final String CODE_PUSH_OLD_HASH_FILE_NAME = "CodePushHash.json";
    public static final String CODE_PUSH_PREFERENCES = "CodePush";
    public static final String CURRENT_PACKAGE_KEY = "currentPackage";
    public static final String DEFAULT_JS_BUNDLE_NAME = "index.android.bundle";
    public static final String DIFF_MANIFEST_FILE_NAME = "hotcodepush.json";
    public static final int DOWNLOAD_BUFFER_SIZE = 1024 * 256;
    public static final String DOWNLOAD_FILE_NAME = "download.zip";
    public static final String DOWNLOAD_PROGRESS_EVENT_NAME = "CodePushDownloadProgress";
    // The time without any data after which a download fails. The same as on iOS.
    public static final int DOWNLOAD_TIMEOUT_MILLIS = 60 * 1000;
    public static final String DOWNLOAD_URL_KEY = "downloadUrl";
    public static final String FAILED_COUNT_KEY = "failedCount";
    // In a failed update: why it failed. One of these two or of the values of CodePushInvalidUpdateException.
    public static final String FAILED_REASON_KEY = "failedReason";
    public static final String FAILED_REASON_CRASHED = "crashed";
    // It ended before it reported ready, and Android knows of no crash. Android 10 and older never know.
    public static final String FAILED_REASON_NO_START = "no_start";
    public static final String FAILED_TIME_KEY = "failedTime";
    public static final String FAILED_UPDATES_KEY = "CODE_PUSH_FAILED_UPDATES";
    public static final String PACKAGE_FILE_NAME = "app.json";
    public static final String PACKAGE_HASH_KEY = "packageHash";
    public static final String PENDING_UPDATE_HASH_KEY = "hash";
    public static final String PENDING_UPDATE_IS_LOADING_KEY = "isLoading";
    public static final String PENDING_UPDATE_IS_INTERRUPTED_KEY = "isInterrupted";
    public static final String PENDING_UPDATE_IS_RETRIED_KEY = "isRetried";
    public static final String PENDING_UPDATE_ENDS_FROM_OUTSIDE_KEY = "endsFromOutside";
    public static final String PENDING_UPDATE_HAD_SCREEN_KEY = "hadScreen";
    public static final String PENDING_UPDATE_PROCESS_ID_KEY = "processId";
    public static final String PENDING_UPDATE_UNKNOWN_STARTS_KEY = "unknownStarts";
    public static final String PENDING_UPDATE_REPLACES_KEY = "replaces";
    public static final String PENDING_UPDATE_CONFIRMED_BEFORE_LOADING_KEY = "confirmedBeforeLoading";
    public static final String PENDING_UPDATE_KEY = "CODE_PUSH_PENDING_UPDATE";
    public static final String PREVIOUS_PACKAGE_KEY = "previousPackage";
    public static final String REACT_NATIVE_LOG_TAG = "ReactNative";
    public static final String RELATIVE_BUNDLE_PATH_KEY = "bundlePath";
    public static final String STATUS_FILE = "codepush.json";
    public static final String UNZIPPED_FOLDER_NAME = "unzipped";
    public static final String CODE_PUSH_APK_BUILD_TIME_KEY = "CODE_PUSH_APK_BUILD_TIME";
    public static final String BUNDLE_JWT_FILE = ".codepushrelease";
    public static final String LATEST_ROLLBACK_INFO_KEY = "LATEST_ROLLBACK_INFO";
    public static final String LATEST_ROLLBACK_PACKAGE_HASH_KEY = "packageHash";
    public static final String LATEST_ROLLBACK_TIME_KEY = "time";
    public static final String LATEST_ROLLBACK_COUNT_KEY = "count";
    public static final String CLIENT_UNIQUE_ID_KEY = "clientUniqueId";
}
