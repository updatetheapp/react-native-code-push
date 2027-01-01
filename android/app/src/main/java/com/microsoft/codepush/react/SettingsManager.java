package com.microsoft.codepush.react;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Process;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

public class SettingsManager {

    // For the pending update: the activity events and the JavaScript change it on different threads, and an
    // app can have more than one instance of this class.
    private static final Object sPendingUpdateLock = new Object();

    private static final int MAX_UNKNOWN_STARTS = 3;
    private static final int MAX_ENDS_FROM_OUTSIDE = 3;

    private SharedPreferences mSettings;

    public SettingsManager(Context applicationContext) {
        mSettings = applicationContext.getSharedPreferences(CodePushConstants.CODE_PUSH_PREFERENCES, 0);
    }

    public JSONArray getFailedUpdates() {
        String failedUpdatesString = mSettings.getString(CodePushConstants.FAILED_UPDATES_KEY, null);
        if (failedUpdatesString == null) {
            return new JSONArray();
        }

        try {
            return new JSONArray(failedUpdatesString);
        } catch (JSONException e) {
            // Unrecognized data format, clear and replace with expected format.
            JSONArray emptyArray = new JSONArray();
            mSettings.edit().putString(CodePushConstants.FAILED_UPDATES_KEY, emptyArray.toString()).commit();
            return emptyArray;
        }
    }

    public JSONObject getPendingUpdate() {
        String pendingUpdateString = mSettings.getString(CodePushConstants.PENDING_UPDATE_KEY, null);
        if (pendingUpdateString == null) {
            return null;
        }

        try {
            return new JSONObject(pendingUpdateString);
        } catch (JSONException e) {
            // Should not happen.
            CodePushUtils.log("Unable to parse pending update metadata " + pendingUpdateString +
                    " stored in SharedPreferences");
            return null;
        }
    }


    public boolean isFailedHash(String packageHash) {
        JSONArray failedUpdates = getFailedUpdates();
        if (packageHash != null) {
            for (int i = 0; i < failedUpdates.length(); i++) {
                try {
                    JSONObject failedPackage = failedUpdates.getJSONObject(i);
                    String failedPackageHash = failedPackage.getString(CodePushConstants.PACKAGE_HASH_KEY);
                    if (packageHash.equals(failedPackageHash)) {
                        return true;
                    }
                } catch (JSONException e) {
                    throw new CodePushUnknownException("Unable to read failedUpdates data stored in SharedPreferences.", e);
                }
            }
        }

        return false;
    }

    public boolean isPendingUpdate(String packageHash) {
        JSONObject pendingUpdate = getPendingUpdate();

        try {
            return pendingUpdate != null &&
                    !pendingUpdate.getBoolean(CodePushConstants.PENDING_UPDATE_IS_LOADING_KEY) &&
                    (packageHash == null || pendingUpdate.getString(CodePushConstants.PENDING_UPDATE_HASH_KEY).equals(packageHash));
        } catch (JSONException e) {
            throw new CodePushUnknownException("Unable to read pending update metadata in isPendingUpdate.", e);
        }
    }

    public void removeFailedUpdates() {
        mSettings.edit().remove(CodePushConstants.FAILED_UPDATES_KEY).commit();
    }

    public void removePendingUpdate() {
        synchronized (sPendingUpdateLock) {
            mSettings.edit().remove(CodePushConstants.PENDING_UPDATE_KEY).commit();
        }
    }

    // The update that runs now works. An update that still waits for a restart keeps its record. Without the
    // record it would not be rolled back when it crashes. It only gets a mark, see isConfirmedBeforeLoading.
    public void confirmLoadingUpdate() {
        synchronized (sPendingUpdateLock) {
            JSONObject pendingUpdate = getPendingUpdate();
            if (pendingUpdate == null || pendingUpdate.optBoolean(CodePushConstants.PENDING_UPDATE_IS_LOADING_KEY, true)) {
                removePendingUpdate();
                return;
            }

            try {
                pendingUpdate.put(CodePushConstants.PENDING_UPDATE_CONFIRMED_BEFORE_LOADING_KEY, true);
                savePendingUpdate(pendingUpdate);
            } catch (JSONException e) {
                // Should not happen.
                throw new CodePushUnknownException("Unable to save pending update.", e);
            }
        }
    }

    // The old bundle runs again after the install, because the app was reloaded without this library. JavaScript
    // then does not see the update as pending any more. An app that reloads for a pending update would otherwise
    // reload for ever.
    public boolean isConfirmedBeforeLoading() {
        JSONObject pendingUpdate = getPendingUpdate();
        return pendingUpdate != null
                && pendingUpdate.optBoolean(CodePushConstants.PENDING_UPDATE_CONFIRMED_BEFORE_LOADING_KEY);
    }

    void savePendingUpdate(JSONObject pendingUpdate) {
        synchronized (sPendingUpdateLock) {
            mSettings.edit().putString(CodePushConstants.PENDING_UPDATE_KEY, pendingUpdate.toString()).commit();
        }
    }

    public void saveFailedUpdate(JSONObject failedPackage) {
        if (failedPackage.isNull(CodePushConstants.PACKAGE_HASH_KEY)) {
            // The list is searched by hash, so there is nothing to remember. An exception here would stop the app.
            return;
        }

        try {
            if (isFailedHash(failedPackage.getString(CodePushConstants.PACKAGE_HASH_KEY))) {
                // Do not need to add the package if it is already in the failedUpdates.
                return;
            }
        } catch (JSONException e) {
            throw new CodePushUnknownException("Unable to read package hash from package.", e);
        }

        String failedUpdatesString = mSettings.getString(CodePushConstants.FAILED_UPDATES_KEY, null);
        JSONArray failedUpdates;
        if (failedUpdatesString == null) {
            failedUpdates = new JSONArray();
        } else {
            try {
                failedUpdates = new JSONArray(failedUpdatesString);
            } catch (JSONException e) {
                // Should not happen.
                throw new CodePushMalformedDataException("Unable to parse failed updates information " +
                        failedUpdatesString + " stored in SharedPreferences", e);
            }
        }

        failedUpdates.put(failedPackage);
        mSettings.edit().putString(CodePushConstants.FAILED_UPDATES_KEY, failedUpdates.toString()).commit();
    }

    public JSONObject getLatestRollbackInfo() {
        String latestRollbackInfoString = mSettings.getString(CodePushConstants.LATEST_ROLLBACK_INFO_KEY, null);
        if (latestRollbackInfoString == null) {
            return null;
        }

        try {
            return new JSONObject(latestRollbackInfoString);
        } catch (JSONException e) {
            // Should not happen.
            CodePushUtils.log("Unable to parse latest rollback metadata " + latestRollbackInfoString +
                    " stored in SharedPreferences");
            return null;
        }
    }

    public void setLatestRollbackInfo(String packageHash) {
        JSONObject latestRollbackInfo = getLatestRollbackInfo();
        int count = 0;

        if (latestRollbackInfo != null) {
            try {
                String latestRollbackPackageHash = latestRollbackInfo.getString(CodePushConstants.LATEST_ROLLBACK_PACKAGE_HASH_KEY);
                if (latestRollbackPackageHash.equals(packageHash)) {
                    count = latestRollbackInfo.getInt(CodePushConstants.LATEST_ROLLBACK_COUNT_KEY);
                }
            } catch (JSONException e) {
                CodePushUtils.log("Unable to parse latest rollback info.");
            }
        } else {
            latestRollbackInfo = new JSONObject();
        }

        try {
            latestRollbackInfo.put(CodePushConstants.LATEST_ROLLBACK_PACKAGE_HASH_KEY, packageHash);
            latestRollbackInfo.put(CodePushConstants.LATEST_ROLLBACK_TIME_KEY, System.currentTimeMillis());
            latestRollbackInfo.put(CodePushConstants.LATEST_ROLLBACK_COUNT_KEY, count + 1);
            mSettings.edit().putString(CodePushConstants.LATEST_ROLLBACK_INFO_KEY, latestRollbackInfo.toString()).commit();
        } catch (JSONException e) {
            throw new CodePushUnknownException("Unable to save latest rollback info.", e);
        }
    }

    public void savePendingUpdate(String packageHash, boolean isLoading) {
        synchronized (sPendingUpdateLock) {
            JSONObject pendingUpdate = new JSONObject();
            try {
                pendingUpdate.put(CodePushConstants.PENDING_UPDATE_HASH_KEY, packageHash);
                pendingUpdate.put(CodePushConstants.PENDING_UPDATE_IS_LOADING_KEY, isLoading);
                if (isLoading) {
                    pendingUpdate.put(CodePushConstants.PENDING_UPDATE_PROCESS_ID_KEY, Process.myPid());
                }
                mSettings.edit().putString(CodePushConstants.PENDING_UPDATE_KEY, pendingUpdate.toString()).commit();
            } catch (JSONException e) {
                // Should not happen.
                throw new CodePushUnknownException("Unable to save pending update.", e);
            }
        }
    }

    // Before the package is switched, so that an update never runs without a record. The record of the update
    // that waited or was loading until now goes along, for the case that the switch does not happen.
    public void savePendingUpdateBeforeInstall(String packageHash) {
        synchronized (sPendingUpdateLock) {
            JSONObject replaced = getPendingUpdate();
            JSONObject pendingUpdate = new JSONObject();
            try {
                pendingUpdate.put(CodePushConstants.PENDING_UPDATE_HASH_KEY, packageHash);
                pendingUpdate.put(CodePushConstants.PENDING_UPDATE_IS_LOADING_KEY, false);
                if (replaced != null) {
                    replaced.remove(CodePushConstants.PENDING_UPDATE_REPLACES_KEY);
                    pendingUpdate.put(CodePushConstants.PENDING_UPDATE_REPLACES_KEY, replaced);
                }
                // One write, because the process can end after each.
                savePendingUpdate(pendingUpdate);
            } catch (JSONException e) {
                // Should not happen.
                throw new CodePushUnknownException("Unable to save pending update.", e);
            }
        }
    }

    // The package was not switched: the record from before the install comes back as it was.
    public void restoreReplacedUpdate() {
        synchronized (sPendingUpdateLock) {
            JSONObject pendingUpdate = getPendingUpdate();
            JSONObject replaced = pendingUpdate == null ? null : pendingUpdate.optJSONObject(CodePushConstants.PENDING_UPDATE_REPLACES_KEY);
            // The running update confirmed during the install, so its record has nothing to protect any more.
            boolean isConfirmed = replaced != null
                    && replaced.optBoolean(CodePushConstants.PENDING_UPDATE_IS_LOADING_KEY)
                    && pendingUpdate.optBoolean(CodePushConstants.PENDING_UPDATE_CONFIRMED_BEFORE_LOADING_KEY);
            if (replaced == null || isConfirmed) {
                removePendingUpdate();
            } else {
                savePendingUpdate(replaced);
            }
        }
    }

    // Remembers if the user left the app while a new update was loading. No-op when none is loading.
    public void setLoadingUpdateInterrupted(boolean isInterrupted) {
        setLoadingUpdateFlag(CodePushConstants.PENDING_UPDATE_IS_INTERRUPTED_KEY, isInterrupted);
    }

    // Remembers that the app showed a screen while a new update was loading. No-op when none is loading.
    public void setLoadingUpdateHadScreen() {
        setLoadingUpdateFlag(CodePushConstants.PENDING_UPDATE_HAD_SCREEN_KEY, true);
    }

    private void setLoadingUpdateFlag(String key, boolean value) {
        synchronized (sPendingUpdateLock) {
            JSONObject pendingUpdate = getPendingUpdate();
            if (pendingUpdate == null
                    || !pendingUpdate.optBoolean(CodePushConstants.PENDING_UPDATE_IS_LOADING_KEY)
                    || pendingUpdate.optBoolean(key) == value) {
                return;
            }

            try {
                pendingUpdate.put(key, value);
                mSettings.edit().putString(CodePushConstants.PENDING_UPDATE_KEY, pendingUpdate.toString()).commit();
            } catch (JSONException e) {
                // Should not happen.
                throw new CodePushUnknownException("Unable to save pending update.", e);
            }
        }
    }

    // Returns true if the last start of the update ended without a crash and the update may start again. After a
    // start with a screen it may do so
    // - MAX_ENDS_FROM_OUTSIDE times when the user or the system ended the app. The limit is for an update that
    //   hangs: the user closes it each time.
    // - once when the cause is not clear.
    // After a start without a screen, for example by a push message, it always may. Only when Android does not know
    // how the process ended, always below version 11, such a start can also be a crash, so it has a limit too.
    boolean retryInterruptedUpdate(ProcessExit.Cause cause) {
        synchronized (sPendingUpdateLock) {
            JSONObject pendingUpdate = getPendingUpdate();
            if (pendingUpdate == null || cause == ProcessExit.Cause.CRASH) {
                return false;
            }

            boolean isCauseKnown = cause != ProcessExit.Cause.UNKNOWN;
            boolean isInterrupted = pendingUpdate.optBoolean(CodePushConstants.PENDING_UPDATE_IS_INTERRUPTED_KEY);
            boolean hadScreen = pendingUpdate.optBoolean(CodePushConstants.PENDING_UPDATE_HAD_SCREEN_KEY);
            if (!isCauseKnown && !isInterrupted) {
                return !hadScreen
                        && pendingUpdate.optBoolean(CodePushConstants.PENDING_UPDATE_IS_LOADING_KEY)
                        && retryUnknownStart(pendingUpdate);
            }

            // The user had left the app before the end that is not clear, so the system ended it in the background.
            boolean isFromOutside = cause == ProcessExit.Cause.ENDED_FROM_OUTSIDE
                    || (cause == ProcessExit.Cause.UNCLEAR && isInterrupted);
            int endsFromOutside = pendingUpdate.optInt(CodePushConstants.PENDING_UPDATE_ENDS_FROM_OUTSIDE_KEY);
            boolean isRetried = pendingUpdate.optBoolean(CodePushConstants.PENDING_UPDATE_IS_RETRIED_KEY);
            if (hadScreen || !isCauseKnown) {
                if (isFromOutside ? endsFromOutside >= MAX_ENDS_FROM_OUTSIDE : isRetried) {
                    return false;
                }
                if (isFromOutside) {
                    endsFromOutside++;
                } else {
                    isRetried = true;
                }
            }

            try {
                pendingUpdate.put(CodePushConstants.PENDING_UPDATE_IS_INTERRUPTED_KEY, false);
                pendingUpdate.put(CodePushConstants.PENDING_UPDATE_HAD_SCREEN_KEY, false);
                pendingUpdate.put(CodePushConstants.PENDING_UPDATE_IS_RETRIED_KEY, isRetried);
                pendingUpdate.put(CodePushConstants.PENDING_UPDATE_ENDS_FROM_OUTSIDE_KEY, endsFromOutside);
                pendingUpdate.put(CodePushConstants.PENDING_UPDATE_PROCESS_ID_KEY, Process.myPid());
                mSettings.edit().putString(CodePushConstants.PENDING_UPDATE_KEY, pendingUpdate.toString()).commit();
                return true;
            } catch (JSONException e) {
                // Should not happen.
                throw new CodePushUnknownException("Unable to save pending update.", e);
            }
        }
    }

    private boolean retryUnknownStart(JSONObject pendingUpdate) {
        int unknownStarts = pendingUpdate.optInt(CodePushConstants.PENDING_UPDATE_UNKNOWN_STARTS_KEY);
        if (unknownStarts >= MAX_UNKNOWN_STARTS) {
            return false;
        }

        try {
            pendingUpdate.put(CodePushConstants.PENDING_UPDATE_UNKNOWN_STARTS_KEY, unknownStarts + 1);
            pendingUpdate.put(CodePushConstants.PENDING_UPDATE_PROCESS_ID_KEY, Process.myPid());
            mSettings.edit().putString(CodePushConstants.PENDING_UPDATE_KEY, pendingUpdate.toString()).commit();
            return true;
        } catch (JSONException e) {
            // Should not happen.
            throw new CodePushUnknownException("Unable to save pending update.", e);
        }
    }

}
