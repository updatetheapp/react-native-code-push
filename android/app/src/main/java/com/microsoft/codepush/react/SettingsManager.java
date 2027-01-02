package com.microsoft.codepush.react;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Process;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.Charset;

public class SettingsManager {

    // For the pending update: the activity events and the JavaScript change it on different threads, and an
    // app can have more than one instance of this class.
    private static final Object sPendingUpdateLock = new Object();

    private static final Object sFailedUpdatesLock = new Object();

    private static final Object sLibraryValuesLock = new Object();

    // All values under one key, so that no name can meet a key of CodePushConstants. The limits are the same on iOS.
    private static final String LIBRARY_VALUES_KEY = "CODE_PUSH_LIBRARY_VALUES";
    private static final int MAX_LIBRARY_KEY_LENGTH = 64;
    private static final int MAX_LIBRARY_VALUE_LENGTH = 4096;
    private static final int MAX_LIBRARY_VALUES = 50;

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

    // Null when this update did not fail on this phone.
    JSONObject getFailedUpdate(String packageHash) {
        JSONArray failedUpdates = getFailedUpdates();
        for (int i = 0; i < failedUpdates.length(); i++) {
            JSONObject failedPackage = failedUpdates.optJSONObject(i);
            if (failedPackage != null && packageHash != null
                    && packageHash.equals(failedPackage.optString(CodePushConstants.PACKAGE_HASH_KEY))) {
                return failedPackage;
            }
        }
        return null;
    }

    // An update that was refused for its signature stays on the list.
    boolean clearFailedUpdate(String packageHash) {
        synchronized (sFailedUpdatesLock) {
            JSONObject failedPackage = getFailedUpdate(packageHash);
            String reason = failedPackage == null ? "" : failedPackage.optString(CodePushConstants.FAILED_REASON_KEY);
            if (failedPackage == null || reason.equals(CodePushInvalidUpdateException.SIGNATURE_MISSING)
                    || reason.equals(CodePushInvalidUpdateException.SIGNATURE_WRONG)) {
                return false;
            }
            saveFailedUpdates(getFailedUpdatesWithout(packageHash));
            return true;
        }
    }

    private JSONArray getFailedUpdatesWithout(String packageHash) {
        JSONArray failedUpdates = getFailedUpdates();
        JSONArray others = new JSONArray();
        for (int i = 0; i < failedUpdates.length(); i++) {
            JSONObject failedPackage = failedUpdates.optJSONObject(i);
            if (failedPackage != null && !packageHash.equals(failedPackage.optString(CodePushConstants.PACKAGE_HASH_KEY))) {
                others.put(failedPackage);
            }
        }
        return others;
    }

    private void saveFailedUpdates(JSONArray failedUpdates) {
        mSettings.edit().putString(CodePushConstants.FAILED_UPDATES_KEY, failedUpdates.toString()).commit();
    }

    // For the log.
    static String describeFailure(JSONObject failedPackage) {
        String start = "The update " + failedPackage.optString(CodePushConstants.PACKAGE_HASH_KEY) + " failed on this phone before. ";
        switch (failedPackage.optString(CodePushConstants.FAILED_REASON_KEY)) {
            case CodePushInvalidUpdateException.SIGNATURE_MISSING:
                return start + "It was refused, because it has no signature and the app has a public key.";
            case CodePushInvalidUpdateException.SIGNATURE_WRONG:
                return start + "It was refused, because its signature does not fit the public key in the app or the content.";
            case CodePushInvalidUpdateException.HASH_WRONG:
                return start + "It was refused, because its content does not fit its hash.";
            case CodePushInvalidUpdateException.NOT_A_PACKAGE:
                return start + "It was refused, because it has no JavaScript bundle or a file name that is not allowed.";
            case CodePushConstants.FAILED_REASON_CRASHED:
                return start + "It was rolled back, because it crashed before it reported ready.";
            case CodePushConstants.FAILED_REASON_NO_START:
                return start + "It was rolled back, because it ended before it reported ready.";
            default:
                return start + "An older version of the library did not save the reason.";
        }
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

    // Returns false when the update is on the list already, or has no hash to remember it by.
    boolean saveFailedUpdate(JSONObject failedPackage, String reason) {
        if (failedPackage.isNull(CodePushConstants.PACKAGE_HASH_KEY)) {
            // An exception here would stop the app.
            return false;
        }

        synchronized (sFailedUpdatesLock) {
            String packageHash = failedPackage.optString(CodePushConstants.PACKAGE_HASH_KEY);
            JSONObject before = getFailedUpdate(packageHash);
            int count = before == null ? 0 : before.optInt(CodePushConstants.FAILED_COUNT_KEY, 1);
            CodePushUtils.setJSONValueForKey(failedPackage, CodePushConstants.FAILED_REASON_KEY, reason);
            CodePushUtils.setJSONValueForKey(failedPackage, CodePushConstants.FAILED_TIME_KEY, System.currentTimeMillis());
            CodePushUtils.setJSONValueForKey(failedPackage, CodePushConstants.FAILED_COUNT_KEY, count + 1);
            saveFailedUpdates(getFailedUpdatesWithout(packageHash).put(failedPackage));
            return before == null;
        }
    }

    // Null takes the key out. Returns false when nothing was saved. Only for one process of the app: each one keeps its
    // own copy of all preferences and writes all of them, so two that write at the same time can overwrite each other.
    boolean setLibraryValue(String key, String value) {
        if (key == null || key.isEmpty() || key.length() > MAX_LIBRARY_KEY_LENGTH
                || (value != null && value.length() > MAX_LIBRARY_VALUE_LENGTH)
                // Half of a character would be another one after the next start.
                || !Charset.forName("UTF-8").newEncoder().canEncode(key + "\n" + (value == null ? "" : value))) {
            return false;
        }

        synchronized (sLibraryValuesLock) {
            try {
                // With null, put removes the key.
                JSONObject values = getLibraryValues().put(key, value);
                return values.length() <= MAX_LIBRARY_VALUES
                        && mSettings.edit().putString(LIBRARY_VALUES_KEY, values.toString()).commit();
            } catch (JSONException | RuntimeException e) {
                CodePushUtils.log("The value could not be saved: " + e);
                return false;
            }
        }
    }

    // Null when there is none.
    String getLibraryValue(String key) {
        return key == null ? null : getLibraryValues().optString(key, null);
    }

    private JSONObject getLibraryValues() {
        try {
            return new JSONObject(mSettings.getString(LIBRARY_VALUES_KEY, "{}"));
        } catch (JSONException e) {
            return new JSONObject();
        }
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

            boolean isFromOutside = cause == ProcessExit.Cause.ENDED_FROM_OUTSIDE;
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
