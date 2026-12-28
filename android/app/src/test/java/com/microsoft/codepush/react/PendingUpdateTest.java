package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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

        assertFalse(settings.retryInterruptedUpdate(null));
    }

    @Test
    public void doesNotRetryAfterACrashDuringTheRetry() {
        settings.savePendingUpdate("hash", true);
        settings.setLoadingUpdateInterrupted(true);
        settings.retryInterruptedUpdate(null);

        assertFalse(settings.retryInterruptedUpdate(null));
    }

    @Test
    public void doesNotRetryWhenTheUserCameBackBeforeTheCrash() {
        settings.savePendingUpdate("hash", true);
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
