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
        // Not reported as a crash. But for example a crash handler that kills its own process looks like this.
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
            return exits.isEmpty() ? Cause.UNKNOWN : toCause(exits.get(0).getReason(), exits.get(0).getStatus());
        } catch (RuntimeException e) {
            CodePushUtils.log(e);
            return Cause.UNKNOWN;
        }
    }

    static Cause toCause(int reason, int status) {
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
            // Android ends a process with SIGKILL, any other signal is a native crash. Not every phone reports
            // an end for memory as such, on the others it is a SIGKILL too.
            case ApplicationExitInfo.REASON_SIGNALED:
                return status == SIGKILL ? Cause.UNCLEAR : Cause.CRASH;
            default:
                return Cause.UNCLEAR;
        }
    }
}
