package com.microsoft.codepush.react;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.os.Build;

import java.util.List;

// Tells how an earlier process of the app ended. Android keeps this since version 11 (API 30).
class ProcessExit {
    private static final int SIGKILL = 9;

    enum Cause {
        // The update can be broken.
        CRASH,
        // The user or the system ended the app. That says nothing about the update.
        ENDED_FROM_OUTSIDE,
        // Not reported as a crash. But a crash handler that kills its own process looks like this.
        UNCLEAR,
        // Android does not know the process. Always so below version 11.
        UNKNOWN
    }

    static Cause getCause(Context context, int processId) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || processId <= 0) {
            return Cause.UNKNOWN;
        }

        try {
            ActivityManager activityManager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            List<ApplicationExitInfo> exits = activityManager.getHistoricalProcessExitReasons(null, processId, 1);
            if (exits.isEmpty()) {
                return Cause.UNKNOWN;
            }
            ApplicationExitInfo exit = exits.get(0);
            return toCause(exit.getReason(), exit.getStatus(), exit.getImportance());
        } catch (RuntimeException e) {
            CodePushUtils.log(e);
            return Cause.UNKNOWN;
        }
    }

    static Cause toCause(int reason, int status, int importance) {
        switch (reason) {
            case ApplicationExitInfo.REASON_CRASH:
            case ApplicationExitInfo.REASON_CRASH_NATIVE:
            case ApplicationExitInfo.REASON_ANR:
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE:
            // Crash handlers of an app can end the process with System.exit().
            case ApplicationExitInfo.REASON_EXIT_SELF:
                return Cause.CRASH;
            case ApplicationExitInfo.REASON_LOW_MEMORY:
            case ApplicationExitInfo.REASON_USER_REQUESTED:
            case ApplicationExitInfo.REASON_USER_STOPPED:
                return Cause.ENDED_FROM_OUTSIDE;
            case ApplicationExitInfo.REASON_SIGNALED:
                // Android ends a process with SIGKILL, any other signal is a native crash.
                if (status != SIGKILL) {
                    return Cause.CRASH;
                }
                break;
            default:
                break;
        }

        // Often Android reports the end of an app in the background only as a SIGKILL or as "other".
        return importance >= ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE
                ? Cause.ENDED_FROM_OUTSIDE
                : Cause.UNCLEAR;
    }
}
