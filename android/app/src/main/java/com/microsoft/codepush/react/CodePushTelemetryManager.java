package com.microsoft.codepush.react;

import android.content.Context;
import android.content.SharedPreferences;

import com.facebook.react.bridge.Arguments;
import com.facebook.react.bridge.ReactApplicationContext;
import com.facebook.react.bridge.ReadableMap;
import com.facebook.react.bridge.WritableMap;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.Set;

public class CodePushTelemetryManager {
    private SharedPreferences mSettings;
    private final String APP_VERSION_KEY = "appVersion";
    private final String DEPLOYMENT_FAILED_STATUS = "DeploymentFailed";
    private final String DEPLOYMENT_KEY_KEY = "deploymentKey";
    private final String DEPLOYMENT_SUCCEEDED_STATUS = "DeploymentSucceeded";
    private final String FAILURE_KEY = "failure";
    private final String LABEL_KEY = "label";
    private final String LAST_DEPLOYMENT_REPORT_KEY = "CODE_PUSH_LAST_DEPLOYMENT_REPORT";
    private final String PACKAGE_KEY = "package";
    private final String PREVIOUS_DEPLOYMENT_KEY_KEY = "previousDeploymentKey";
    private final String PREVIOUS_LABEL_OR_APP_VERSION_KEY = "previousLabelOrAppVersion";
    private final String RETRY_DEPLOYMENT_REPORT_KEY = "CODE_PUSH_RETRY_DEPLOYMENT_REPORT";
    private final String STATUS_KEY = "status";
    // The server can refuse a report for ever. After a failed report of a rollback the other reports go first,
    // and after one of those failed, the rollback goes first again.
    private final String LAST_ROLLBACK_REPORT_FAILED_KEY = "CODE_PUSH_LAST_ROLLBACK_REPORT_FAILED";
    // In the order of the reports.
    private final String UNREPORTED_ROLLBACKS_KEY = "CODE_PUSH_UNREPORTED_ROLLBACKS";

    // The start of the app writes the list, the tasks of the module read it and write it.
    private static final Object sUnreportedRollbacksLock = new Object();

    // JavaScript has the reports of these rollbacks, and did not say yet if they were sent.
    private final Set<String> mRollbacksInReport = new HashSet<>();
    private final SettingsManager mSettingsManager;
    private final UpdateErrors mUpdateErrors;

    public CodePushTelemetryManager(Context applicationContext) {
        mSettings = applicationContext.getSharedPreferences(CodePushConstants.CODE_PUSH_PREFERENCES, 0);
        mSettingsManager = new SettingsManager(applicationContext);
        mUpdateErrors = new UpdateErrors(applicationContext);
    }

    public WritableMap getBinaryUpdateReport(String appVersion) {
        String previousStatusReportIdentifier = this.getPreviousStatusReportIdentifier();
        WritableMap reportMap = null;
        if (previousStatusReportIdentifier == null) {
            this.clearRetryStatusReport();
            reportMap = Arguments.createMap();
            reportMap.putString(APP_VERSION_KEY, appVersion);
        } else if (!previousStatusReportIdentifier.equals(appVersion)) {
            this.clearRetryStatusReport();
            reportMap = Arguments.createMap();
            if (this.isStatusReportIdentifierCodePushLabel(previousStatusReportIdentifier)) {
                String previousDeploymentKey = this.getDeploymentKeyFromStatusReportIdentifier(previousStatusReportIdentifier);
                String previousLabel = this.getVersionLabelFromStatusReportIdentifier(previousStatusReportIdentifier);
                reportMap.putString(APP_VERSION_KEY, appVersion);
                reportMap.putString(PREVIOUS_DEPLOYMENT_KEY_KEY, previousDeploymentKey);
                reportMap.putString(PREVIOUS_LABEL_OR_APP_VERSION_KEY, previousLabel);
            } else {
                // Previous status report was with a binary app version.
                reportMap.putString(APP_VERSION_KEY, appVersion);
                reportMap.putString(PREVIOUS_LABEL_OR_APP_VERSION_KEY, previousStatusReportIdentifier);
            }
        }

        return reportMap;
    }

    public WritableMap getRetryStatusReport() {
        String retryStatusReportString = mSettings.getString(RETRY_DEPLOYMENT_REPORT_KEY, null);
        if (retryStatusReportString != null) {
            clearRetryStatusReport();
            try {
                JSONObject retryStatusReport = new JSONObject(retryStatusReportString);
                return CodePushUtils.convertJsonObjectToWritable(retryStatusReport);
            } catch (JSONException e) {
                e.printStackTrace();
            }
        }

        return null;
    }

    public WritableMap getRollbackReport(WritableMap lastFailedPackage) {
        WritableMap reportMap =  Arguments.createMap();
        String packageHash = CodePushUtils.tryGetString(lastFailedPackage, CodePushConstants.PACKAGE_HASH_KEY);
        reportMap.putMap(PACKAGE_KEY, lastFailedPackage);
        reportMap.putString(STATUS_KEY, DEPLOYMENT_FAILED_STATUS);
        if (mUpdateErrors.isOn() && packageHash != null) {
            addFailure(reportMap, packageHash);
        }
        return reportMap;
    }

    private void addFailure(WritableMap reportMap, String packageHash) {
        JSONObject error = mUpdateErrors.get(packageHash);
        JSONObject failedPackage = mSettingsManager.getFailedUpdate(packageHash);
        // JavaScript can take the update off the list before the report.
        String reason = failedPackage == null ? null : failedPackage.optString(CodePushConstants.FAILED_REASON_KEY, null);
        if (reason == null && error == null) {
            return;
        }

        WritableMap failure = Arguments.createMap();
        failure.putString("reason", reason == null ? CodePushConstants.FAILED_REASON_CRASHED : reason);
        if (error != null) {
            for (String key : new String[]{UpdateErrors.NAME_KEY, UpdateErrors.MESSAGE_KEY, UpdateErrors.STACK_KEY}) {
                if (error.has(key)) {
                    failure.putString(key, error.optString(key));
                }
            }
        }
        reportMap.putMap(FAILURE_KEY, failure);
    }

    void observeErrors() {
        mUpdateErrors.observe(mSettingsManager);
    }

    void observeLoadingErrors(ReactApplicationContext reactContext) {
        mUpdateErrors.observeLoading(reactContext, mSettingsManager);
    }

    boolean hasError(String packageHash) {
        return mUpdateErrors.get(packageHash) != null;
    }

    // An error belongs to the update that is installed and not ready, or to a report that the server does not have yet.
    void removeOldErrors() {
        JSONObject pendingUpdate = mSettingsManager.getPendingUpdate();
        String pendingHash = pendingUpdate == null ? null : pendingUpdate.optString(CodePushConstants.PENDING_UPDATE_HASH_KEY);
        mUpdateErrors.keepOnly(hash -> hash.equals(pendingHash) || isUnreportedRollback(hash));
    }

    // Kept until JavaScript says that the report was sent, also when the process ends before.
    void saveUnreportedRollback(JSONObject failedPackage) {
        String packageHash = failedPackage.optString(CodePushConstants.PACKAGE_HASH_KEY);
        synchronized (sUnreportedRollbacksLock) {
            JSONArray rollbacks = getUnreportedRollbacksWithout(packageHash);
            rollbacks.put(failedPackage);
            saveUnreportedRollbacks(rollbacks);
            setLastRollbackReportFailed(false);
            mRollbacksInReport.remove(packageHash);
        }
    }

    boolean isUnreportedRollback(String packageHash) {
        synchronized (sUnreportedRollbacksLock) {
            return getUnreportedRollbacksWithout(packageHash).length() < getUnreportedRollbacks().length();
        }
    }

    boolean didLastRollbackReportFail() {
        return "true".equals(mSettings.getString(LAST_ROLLBACK_REPORT_FAILED_KEY, null));
    }

    private void setLastRollbackReportFailed(boolean didFail) {
        mSettings.edit().putString(LAST_ROLLBACK_REPORT_FAILED_KEY, String.valueOf(didFail)).commit();
    }

    // Each rollback comes once, until its report failed or the app starts again.
    WritableMap getNextRollbackReport() {
        synchronized (sUnreportedRollbacksLock) {
            JSONArray rollbacks = getUnreportedRollbacks();
            for (int i = 0; i < rollbacks.length(); i++) {
                JSONObject rollback = rollbacks.optJSONObject(i);
                if (rollback != null && mRollbacksInReport.add(rollback.optString(CodePushConstants.PACKAGE_HASH_KEY))) {
                    return getRollbackReport(CodePushUtils.convertJsonObjectToWritable(rollback));
                }
            }
            return null;
        }
    }

    private JSONArray getUnreportedRollbacks() {
        try {
            return new JSONArray(mSettings.getString(UNREPORTED_ROLLBACKS_KEY, "[]"));
        } catch (JSONException e) {
            CodePushUtils.log(e);
            return new JSONArray();
        }
    }

    private JSONArray getUnreportedRollbacksWithout(String packageHash) {
        JSONArray rollbacks = getUnreportedRollbacks();
        JSONArray others = new JSONArray();
        for (int i = 0; i < rollbacks.length(); i++) {
            JSONObject rollback = rollbacks.optJSONObject(i);
            if (rollback != null && !rollback.optString(CodePushConstants.PACKAGE_HASH_KEY).equals(packageHash)) {
                others.put(rollback);
            }
        }
        return others;
    }

    private void saveUnreportedRollbacks(JSONArray rollbacks) {
        mSettings.edit().putString(UNREPORTED_ROLLBACKS_KEY, rollbacks.toString()).commit();
    }

    private void moveUnreportedRollbackToTheEnd(String packageHash) {
        JSONArray rollbacks = getUnreportedRollbacks();
        JSONArray sorted = getUnreportedRollbacksWithout(packageHash);
        for (int i = 0; i < rollbacks.length(); i++) {
            JSONObject rollback = rollbacks.optJSONObject(i);
            if (rollback != null && rollback.optString(CodePushConstants.PACKAGE_HASH_KEY).equals(packageHash)) {
                sorted.put(rollback);
            }
        }
        saveUnreportedRollbacks(sorted);
    }

    private String getHashOfRollbackReport(ReadableMap statusReport) {
        boolean isRollback = statusReport.hasKey(STATUS_KEY)
                && DEPLOYMENT_FAILED_STATUS.equals(statusReport.getString(STATUS_KEY))
                && statusReport.hasKey(PACKAGE_KEY);
        return isRollback
                ? CodePushUtils.tryGetString(statusReport.getMap(PACKAGE_KEY), CodePushConstants.PACKAGE_HASH_KEY)
                : null;
    }

    public WritableMap getUpdateReport(WritableMap currentPackage) {
        String currentPackageIdentifier = this.getPackageStatusReportIdentifier(currentPackage);
        String previousStatusReportIdentifier = this.getPreviousStatusReportIdentifier();
        WritableMap reportMap = null;
        if (currentPackageIdentifier != null) {
            if (previousStatusReportIdentifier == null) {
                this.clearRetryStatusReport();
                reportMap = Arguments.createMap();
                reportMap.putMap(PACKAGE_KEY, currentPackage);
                reportMap.putString(STATUS_KEY, DEPLOYMENT_SUCCEEDED_STATUS);
            } else if (!previousStatusReportIdentifier.equals(currentPackageIdentifier)) {
                this.clearRetryStatusReport();
                reportMap = Arguments.createMap();
                if (this.isStatusReportIdentifierCodePushLabel(previousStatusReportIdentifier)) {
                    String previousDeploymentKey = this.getDeploymentKeyFromStatusReportIdentifier(previousStatusReportIdentifier);
                    String previousLabel = this.getVersionLabelFromStatusReportIdentifier(previousStatusReportIdentifier);
                    reportMap.putMap(PACKAGE_KEY, currentPackage);
                    reportMap.putString(STATUS_KEY, DEPLOYMENT_SUCCEEDED_STATUS);
                    reportMap.putString(PREVIOUS_DEPLOYMENT_KEY_KEY, previousDeploymentKey);
                    reportMap.putString(PREVIOUS_LABEL_OR_APP_VERSION_KEY, previousLabel);
                } else {
                    // Previous status report was with a binary app version.
                    reportMap.putMap(PACKAGE_KEY, currentPackage);
                    reportMap.putString(STATUS_KEY, DEPLOYMENT_SUCCEEDED_STATUS);
                    reportMap.putString(PREVIOUS_LABEL_OR_APP_VERSION_KEY, previousStatusReportIdentifier);
                }
            }
        }

        return reportMap;
    }

    public void recordStatusReported(ReadableMap statusReport) {
        // A rollback does not change the last reported version. It only has nothing to report any more.
        if (statusReport.hasKey(STATUS_KEY) && DEPLOYMENT_FAILED_STATUS.equals(statusReport.getString(STATUS_KEY))) {
            synchronized (sUnreportedRollbacksLock) {
                String packageHash = getHashOfRollbackReport(statusReport);
                saveUnreportedRollbacks(getUnreportedRollbacksWithout(packageHash));
                mRollbacksInReport.remove(packageHash);
            }
            removeOldErrors();
            return;
        }
        
        if (statusReport.hasKey(APP_VERSION_KEY)) {
            saveStatusReportedForIdentifier(statusReport.getString(APP_VERSION_KEY));
        } else if (statusReport.hasKey(PACKAGE_KEY)) {
            String packageIdentifier = getPackageStatusReportIdentifier(statusReport.getMap(PACKAGE_KEY));
            saveStatusReportedForIdentifier(packageIdentifier);
        }
    }

    public void saveStatusReportForRetry(ReadableMap statusReport) {
        synchronized (sUnreportedRollbacksLock) {
            String packageHash = getHashOfRollbackReport(statusReport);
            if (packageHash != null && isUnreportedRollback(packageHash)) {
                // Still in the list, so it does not take the place of another report.
                moveUnreportedRollbackToTheEnd(packageHash);
                setLastRollbackReportFailed(true);
                mRollbacksInReport.remove(packageHash);
                return;
            }
        }

        setLastRollbackReportFailed(false);
        JSONObject statusReportJSON = CodePushUtils.convertReadableToJsonObject(statusReport);
        // Nothing would remove the text of the error there when the option is gone.
        statusReportJSON.remove(FAILURE_KEY);
        mSettings.edit().putString(RETRY_DEPLOYMENT_REPORT_KEY, statusReportJSON.toString()).commit();
    }

    private void clearRetryStatusReport() {
        mSettings.edit().remove(RETRY_DEPLOYMENT_REPORT_KEY).commit();
    }

    private String getDeploymentKeyFromStatusReportIdentifier(String statusReportIdentifier) {
        String[] parsedIdentifier = statusReportIdentifier.split(":");
        if (parsedIdentifier.length > 0) {
            return parsedIdentifier[0];
        } else {
            return null;
        }
    }

    private String getPackageStatusReportIdentifier(ReadableMap updatePackage) {
        // Because deploymentKeys can be dynamically switched, we use a
        // combination of the deploymentKey and label as the packageIdentifier.
        String deploymentKey = CodePushUtils.tryGetString(updatePackage, DEPLOYMENT_KEY_KEY);
        String label = CodePushUtils.tryGetString(updatePackage, LABEL_KEY);
        if (deploymentKey != null && label != null) {
            return deploymentKey + ":" + label;
        } else {
            return null;
        }
    }

    private String getPreviousStatusReportIdentifier() {
        return mSettings.getString(LAST_DEPLOYMENT_REPORT_KEY, null);
    }

    private String getVersionLabelFromStatusReportIdentifier(String statusReportIdentifier) {
        String[] parsedIdentifier = statusReportIdentifier.split(":");
        if (parsedIdentifier.length > 1) {
            return parsedIdentifier[1];
        } else {
            return null;
        }
    }

    private boolean isStatusReportIdentifierCodePushLabel(String statusReportIdentifier) {
        return statusReportIdentifier != null && statusReportIdentifier.contains(":");
    }

    private void saveStatusReportedForIdentifier(String appVersionOrPackageIdentifier) {
        mSettings.edit().putString(LAST_DEPLOYMENT_REPORT_KEY, appVersionOrPackageIdentifier).commit();
    }
}
