package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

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
        assertTrue(settings.retryInterruptedUpdate(null));

        settings.setLoadingUpdateInterrupted(true);
        assertFalse(settings.retryInterruptedUpdate(null));
    }

    @Test
    public void doesNotRetryAfterACrash() {
        settings.savePendingUpdate("hash", true);
        settings.setLoadingUpdateHadScreen();

        assertFalse(settings.retryInterruptedUpdate(null));
    }

    @Test
    public void doesNotRetryAfterACrashDuringTheRetry() {
        settings.savePendingUpdate("hash", true);
        settings.setLoadingUpdateInterrupted(true);
        settings.retryInterruptedUpdate(null);
        settings.setLoadingUpdateHadScreen();

        assertFalse(settings.retryInterruptedUpdate(null));
    }

    @Test
    public void doesNotRetryWhenTheUserCameBackBeforeTheCrash() {
        settings.savePendingUpdate("hash", true);
        settings.setLoadingUpdateHadScreen();
        settings.setLoadingUpdateInterrupted(true);
        settings.setLoadingUpdateInterrupted(false);

        assertFalse(settings.retryInterruptedUpdate(null));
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
        assertTrue(settings.retryInterruptedUpdate(null));

        settings.setLoadingUpdateHadScreen();
        assertFalse(settings.retryInterruptedUpdate(null));
    }

    @Test
    public void theNumberOfUnknownStartsWithoutAScreenHasALimit() {
        settings.savePendingUpdate("hash", true);
        int retries = 0;
        while (retries < 50 && settings.retryInterruptedUpdate(null)) {
            retries++;
        }

        assertEquals(3, retries);
    }

    @Test
    public void givesTheNextUpdateItsOwnRetry() {
        settings.savePendingUpdate("first", true);
        settings.setLoadingUpdateInterrupted(true);
        settings.retryInterruptedUpdate(null);

        settings.savePendingUpdate("second", true);
        settings.setLoadingUpdateInterrupted(true);

        assertTrue(settings.retryInterruptedUpdate(null));
    }

    @Test
    public void readsTheDataOfVersion901() {
        stored.put(CodePushConstants.PENDING_UPDATE_KEY, "{\"hash\":\"new\",\"isLoading\":false}");
        stored.put(CodePushConstants.FAILED_UPDATES_KEY, "[{\"packageHash\":\"broken\"}]");

        assertTrue(settings.isPendingUpdate("new"));
        assertTrue(settings.isFailedHash("broken"));
        assertFalse(settings.retryInterruptedUpdate(null));
    }

    @Test
    public void retriesOnceWhenTheAppWasKilledWithoutACrash() {
        settings.savePendingUpdate("hash", true);
        settings.setLoadingUpdateHadScreen();
        assertTrue(settings.retryInterruptedUpdate(false));

        settings.setLoadingUpdateHadScreen();
        assertFalse(settings.retryInterruptedUpdate(false));
    }

    @Test
    public void doesNotCountStartsWithoutAScreen() {
        settings.savePendingUpdate("hash", true);
        assertTrue(settings.retryInterruptedUpdate(false));
        assertTrue(settings.retryInterruptedUpdate(false));

        settings.setLoadingUpdateHadScreen();
        assertTrue(settings.retryInterruptedUpdate(false));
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
            if (!settings.retryInterruptedUpdate(false)) {
                break;
            }
            starts++;
        }

        assertEquals(2, starts);
    }

    // The activity is already on the screen when the update starts.
    @Test
    public void rollsBackAHangingUpdateAfterAnImmediateInstall() {
        settings.savePendingUpdate("hash", true);
        InterruptedStartObserver observer = new InterruptedStartObserver(settings);
        observer.onActivityPaused(activity(false));
        int starts = 1;
        while (starts < 50 && settings.retryInterruptedUpdate(false)) {
            starts++;
            observer.onActivityCreated(activity(false), null);
            observer.onActivityResumed(activity(false));
            observer.onActivityPaused(activity(false));
        }

        assertEquals(2, starts);
    }

    @Test
    public void neverRetriesAfterACrash() {
        settings.savePendingUpdate("hash", true);
        settings.setLoadingUpdateInterrupted(true);

        assertFalse(settings.retryInterruptedUpdate(true));
    }

    @Test
    public void tellsACrashFromOtherEndsOfTheProcess() {
        assertTrue(ProcessExit.isCrash(ApplicationExitInfo.REASON_CRASH, 0));
        assertTrue(ProcessExit.isCrash(ApplicationExitInfo.REASON_CRASH_NATIVE, 0));
        assertTrue(ProcessExit.isCrash(ApplicationExitInfo.REASON_ANR, 0));
        assertTrue(ProcessExit.isCrash(ApplicationExitInfo.REASON_EXIT_SELF, 0));
        assertFalse(ProcessExit.isCrash(ApplicationExitInfo.REASON_LOW_MEMORY, 0));
        assertFalse(ProcessExit.isCrash(ApplicationExitInfo.REASON_USER_REQUESTED, 0));
        assertFalse(ProcessExit.isCrash(ApplicationExitInfo.REASON_SIGNALED, 9));
        assertTrue(ProcessExit.isCrash(ApplicationExitInfo.REASON_SIGNALED, 11));
    }

    @Test
    public void takesAPauseOfTheScreenForAnInterruption() {
        settings.savePendingUpdate("hash", true);

        new InterruptedStartObserver(settings).onActivityPaused(activity(/* isFinishing */ false));

        assertTrue(settings.retryInterruptedUpdate(null));
    }

    @Test
    public void doesNotTakeThePauseAfterACrashForAnInterruption() {
        settings.savePendingUpdate("hash", true);

        new InterruptedStartObserver(settings).onActivityPaused(activity(/* isFinishing */ true));

        assertFalse(settings.retryInterruptedUpdate(null));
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
