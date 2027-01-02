package com.microsoft.codepush.react;

import static android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED;
import static android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
import static android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE;
import static android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import com.microsoft.codepush.react.ProcessExit.Cause;

import org.junit.Before;
import org.junit.Test;

import java.util.Map;

public class PendingUpdateTest {
    private final FakePreferences preferences = new FakePreferences();
    private final Map<String, String> stored = preferences.stored;
    private SettingsManager settings;

    @Before
    public void setUp() {
        settings = new SettingsManager(contextWithPreferences());
    }

    @Test
    public void retriesAnInterruptedStartOnlyOnce() {
        settings.savePendingUpdate("hash", true);

        settings.setLoadingUpdateInterrupted(true);
        assertTrue(settings.retryInterruptedUpdate(Cause.UNKNOWN));

        settings.setLoadingUpdateInterrupted(true);
        assertFalse(settings.retryInterruptedUpdate(Cause.UNKNOWN));
    }

    @Test
    public void doesNotRetryAfterACrash() {
        settings.savePendingUpdate("hash", true);
        settings.setLoadingUpdateHadScreen();

        assertFalse(settings.retryInterruptedUpdate(Cause.UNKNOWN));
    }

    @Test
    public void doesNotRetryAfterACrashDuringTheRetry() {
        settings.savePendingUpdate("hash", true);
        settings.setLoadingUpdateInterrupted(true);
        settings.retryInterruptedUpdate(Cause.UNKNOWN);
        settings.setLoadingUpdateHadScreen();

        assertFalse(settings.retryInterruptedUpdate(Cause.UNKNOWN));
    }

    @Test
    public void doesNotRetryWhenTheUserCameBackBeforeTheCrash() {
        settings.savePendingUpdate("hash", true);
        settings.setLoadingUpdateHadScreen();
        settings.setLoadingUpdateInterrupted(true);
        settings.setLoadingUpdateInterrupted(false);

        assertFalse(settings.retryInterruptedUpdate(Cause.UNKNOWN));
    }

    @Test
    public void keepsTheRecordOfAnUpdateThatIsNotLoading() {
        settings.savePendingUpdate("hash", false);
        String before = stored.get(CodePushConstants.PENDING_UPDATE_KEY);

        settings.setLoadingUpdateInterrupted(true);

        assertEquals(before, stored.get(CodePushConstants.PENDING_UPDATE_KEY));
        assertTrue(settings.isPendingUpdate("hash"));
    }

    // Android 10 and older do not tell how the process ended.
    @Test
    public void startsWithoutAScreenAreTriedAgainWhenTheEndOfTheProcessIsUnknown() {
        settings.savePendingUpdate("hash", true);
        assertTrue(settings.retryInterruptedUpdate(Cause.UNKNOWN));

        settings.setLoadingUpdateHadScreen();
        assertFalse(settings.retryInterruptedUpdate(Cause.UNKNOWN));
    }

    @Test
    public void theNumberOfUnknownStartsWithoutAScreenHasALimit() {
        settings.savePendingUpdate("hash", true);
        int retries = 0;
        while (retries < 50 && settings.retryInterruptedUpdate(Cause.UNKNOWN)) {
            retries++;
        }

        assertEquals(3, retries);
    }

    @Test
    public void givesTheNextUpdateItsOwnRetry() {
        settings.savePendingUpdate("first", true);
        settings.setLoadingUpdateInterrupted(true);
        settings.retryInterruptedUpdate(Cause.UNKNOWN);

        settings.savePendingUpdate("second", true);
        settings.setLoadingUpdateInterrupted(true);

        assertTrue(settings.retryInterruptedUpdate(Cause.UNKNOWN));
    }

    @Test
    public void readsTheDataOfVersion901() {
        stored.put(CodePushConstants.PENDING_UPDATE_KEY, "{\"hash\":\"new\",\"isLoading\":false}");
        stored.put(CodePushConstants.FAILED_UPDATES_KEY, "[{\"packageHash\":\"broken\"}]");

        assertTrue(settings.isPendingUpdate("new"));
        assertTrue(settings.isFailedHash("broken"));
        assertFalse(settings.retryInterruptedUpdate(Cause.UNKNOWN));
    }

    @Test
    public void anUpdateThatTheUserOrTheSystemEndsStays() {
        settings.savePendingUpdate("hash", true);

        for (int end = 1; end <= 3; end++) {
            settings.setLoadingUpdateHadScreen();
            assertTrue("end " + end, settings.retryInterruptedUpdate(Cause.ENDED_FROM_OUTSIDE));
        }
    }

    // A crash handler that kills its own process.
    @Test
    public void anEndOnTheScreenWithoutAClearCauseIsRetriedOnce() {
        settings.savePendingUpdate("hash", true);
        settings.setLoadingUpdateHadScreen();
        assertTrue(settings.retryInterruptedUpdate(Cause.UNCLEAR));

        settings.setLoadingUpdateHadScreen();
        assertFalse(settings.retryInterruptedUpdate(Cause.UNCLEAR));
    }

    @Test
    public void anEndFromOutsideDoesNotUseUpTheRetry() {
        settings.savePendingUpdate("hash", true);
        settings.setLoadingUpdateHadScreen();
        assertTrue(settings.retryInterruptedUpdate(Cause.ENDED_FROM_OUTSIDE));

        settings.setLoadingUpdateHadScreen();
        assertTrue(settings.retryInterruptedUpdate(Cause.UNCLEAR));
        settings.setLoadingUpdateHadScreen();
        assertFalse(settings.retryInterruptedUpdate(Cause.UNCLEAR));
    }

    @Test
    public void aCrashAfterAnEndFromOutsideIsNotRetried() {
        settings.savePendingUpdate("hash", true);
        settings.setLoadingUpdateHadScreen();
        assertTrue(settings.retryInterruptedUpdate(Cause.ENDED_FROM_OUTSIDE));

        settings.setLoadingUpdateHadScreen();
        assertFalse(settings.retryInterruptedUpdate(Cause.CRASH));
    }

    @Test
    public void doesNotCountStartsWithoutAScreen() {
        settings.savePendingUpdate("hash", true);
        assertTrue(settings.retryInterruptedUpdate(Cause.ENDED_FROM_OUTSIDE));
        assertTrue(settings.retryInterruptedUpdate(Cause.ENDED_FROM_OUTSIDE));

        settings.setLoadingUpdateHadScreen();
        assertTrue(settings.retryInterruptedUpdate(Cause.ENDED_FROM_OUTSIDE));
    }

    // The template creates the plugin inside Activity.onCreate, after Android has sent onActivityCreated.
    // So the observer gets no onActivityCreated for the first activity.
    @Test
    public void rollsBackAHangingUpdateWithoutTheEventOfTheCreatedActivity() {
        settings.savePendingUpdate("hash", true);
        int starts = 1;
        while (starts < 50) {
            InterruptedStartObserver observer = new InterruptedStartObserver(settings);
            observer.onActivityStarted(activity(false));
            observer.onActivityResumed(activity(false));
            observer.onActivityPaused(activity(false));
            if (!settings.retryInterruptedUpdate(Cause.ENDED_FROM_OUTSIDE)) {
                break;
            }
            starts++;
        }

        assertEquals(4, starts);
    }

    // The activity is already on the screen when the update starts.
    @Test
    public void rollsBackAHangingUpdateAfterAnImmediateInstall() {
        settings.savePendingUpdate("hash", true);
        InterruptedStartObserver observer = new InterruptedStartObserver(settings);
        observer.onActivityPaused(activity(false));
        int starts = 1;
        while (starts < 50 && settings.retryInterruptedUpdate(Cause.ENDED_FROM_OUTSIDE)) {
            starts++;
            observer.onActivityCreated(activity(false), null);
            observer.onActivityResumed(activity(false));
            observer.onActivityPaused(activity(false));
        }

        assertEquals(4, starts);
    }

    @Test
    public void neverRetriesAfterACrash() {
        settings.savePendingUpdate("hash", true);
        settings.setLoadingUpdateInterrupted(true);

        assertFalse(settings.retryInterruptedUpdate(Cause.CRASH));
    }

    @Test
    public void tellsACrashFromOtherEndsOfTheProcess() {
        for (int importance : new int[]{IMPORTANCE_FOREGROUND, IMPORTANCE_CACHED}) {
            assertEquals(Cause.CRASH, ProcessExit.toCause(ApplicationExitInfo.REASON_CRASH, 0, importance));
            assertEquals(Cause.CRASH, ProcessExit.toCause(ApplicationExitInfo.REASON_CRASH_NATIVE, 0, importance));
            assertEquals(Cause.CRASH, ProcessExit.toCause(ApplicationExitInfo.REASON_ANR, 0, importance));
            assertEquals(Cause.CRASH, ProcessExit.toCause(ApplicationExitInfo.REASON_EXIT_SELF, 0, importance));
            assertEquals(Cause.CRASH, ProcessExit.toCause(ApplicationExitInfo.REASON_SIGNALED, 11, importance));
            assertEquals(Cause.ENDED_FROM_OUTSIDE, ProcessExit.toCause(ApplicationExitInfo.REASON_LOW_MEMORY, 0, importance));
            assertEquals(Cause.ENDED_FROM_OUTSIDE, ProcessExit.toCause(ApplicationExitInfo.REASON_USER_REQUESTED, 0, importance));
        }
    }

    // Many phones report the end of an app in the background only like this. A crash handler that kills its own
    // process does it while the app is on the screen.
    @Test
    public void anEndWithoutAClearReasonCountsByThePlaceOfTheApp() {
        assertEquals(Cause.ENDED_FROM_OUTSIDE, ProcessExit.toCause(ApplicationExitInfo.REASON_SIGNALED, 9, IMPORTANCE_CACHED));
        assertEquals(Cause.ENDED_FROM_OUTSIDE, ProcessExit.toCause(ApplicationExitInfo.REASON_OTHER, 0, IMPORTANCE_SERVICE));
        assertEquals(Cause.UNCLEAR, ProcessExit.toCause(ApplicationExitInfo.REASON_SIGNALED, 9, IMPORTANCE_FOREGROUND));
        assertEquals(Cause.UNCLEAR, ProcessExit.toCause(ApplicationExitInfo.REASON_OTHER, 0, IMPORTANCE_VISIBLE));
    }

    @Test
    public void takesAPauseOfTheScreenForAnInterruption() {
        settings.savePendingUpdate("hash", true);

        new InterruptedStartObserver(settings).onActivityPaused(activity(/* isFinishing */ false));

        assertTrue(settings.retryInterruptedUpdate(Cause.UNKNOWN));
    }

    @Test
    public void doesNotTakeThePauseAfterACrashForAnInterruption() {
        settings.savePendingUpdate("hash", true);

        new InterruptedStartObserver(settings).onActivityPaused(activity(/* isFinishing */ true));

        assertFalse(settings.retryInterruptedUpdate(Cause.UNKNOWN));
    }

    // The pause of the activity must not write back an update that JavaScript has just reported as ready.
    @Test
    public void aPauseDoesNotBringBackAnUpdateThatIsReady() throws InterruptedException {
        for (int i = 0; i < 2000; i++) {
            settings.savePendingUpdate("hash", true);
            Thread ready = new Thread(() -> new SettingsManager(contextWithPreferences()).removePendingUpdate());
            ready.start();
            settings.setLoadingUpdateInterrupted(true);
            ready.join();

            assertNull(settings.getPendingUpdate());
        }
    }

    private Activity activity(boolean isFinishing) {
        return new Activity() {
            @Override
            public boolean isFinishing() {
                return isFinishing;
            }
        };
    }

    private Context contextWithPreferences() {
        return new ContextWrapper(null) {
            @Override
            public SharedPreferences getSharedPreferences(String name, int mode) {
                return preferences.create();
            }
        };
    }
}
