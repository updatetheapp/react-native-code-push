package com.microsoft.codepush.react;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.os.Build;

import java.util.List;

// Tells how an earlier process of the app ended. Android keeps this since version 11 (API 30).
class ProcessExit {
    private static final int SIGKILL = 9;

    // Returns null if Android does not know the process.
    static Boolean hasCrashed(Context context, int processId) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || processId <= 0) {
            return null;
        }

        try {
            ActivityManager activityManager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            List<ApplicationExitInfo> exits = activityManager.getHistoricalProcessExitReasons(null, processId, 1);
            return exits.isEmpty() ? null : isCrash(exits.get(0).getReason(), exits.get(0).getStatus());
        } catch (RuntimeException e) {
            CodePushUtils.log(e);
            return null;
        }
    }

    static boolean isCrash(int reason, int status) {
        switch (reason) {
            case ApplicationExitInfo.REASON_CRASH:
            case ApplicationExitInfo.REASON_CRASH_NATIVE:
            case ApplicationExitInfo.REASON_ANR:
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE:
            // Crash handlers of an app can end the process with System.exit().
            case ApplicationExitInfo.REASON_EXIT_SELF:
                return true;
            // Android ends a process with SIGKILL, any other signal is a native crash.
            case ApplicationExitInfo.REASON_SIGNALED:
                return status != SIGKILL;
            default:
                return false;
        }
    }
}
