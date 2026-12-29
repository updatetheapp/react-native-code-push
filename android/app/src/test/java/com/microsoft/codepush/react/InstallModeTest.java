package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.os.Handler;

import com.facebook.react.common.LifecycleState;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.util.Collections;

// Two updates that the same process installs. The mode and the delay of the last one count.
public class InstallModeTest {
    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private final Activity activity = new Activity();
    private RunningApp app;

    @Before
    public void startTheApp() throws IOException {
        Handler.delays.clear();
        Handler.lastRunnable = null;
        files.newFolder("CodePush");
        app = new RunningApp(files.getRoot());
    }

    @After
    public void stopTheApp() {
        app.stop();
    }

    @Test
    public void suspendAfterResumeWaitsForItsOwnDelay() {
        install("first", CodePushInstallMode.ON_NEXT_RESUME, 0);
        install("second", CodePushInstallMode.ON_NEXT_SUSPEND, 300);

        app.goToTheBackground();

        assertEquals(Collections.singletonList(300000L), Handler.delays);
    }

    @Test
    public void theSecondSuspendUsesItsOwnDelay() {
        install("first", CodePushInstallMode.ON_NEXT_SUSPEND, 0);
        install("second", CodePushInstallMode.ON_NEXT_SUSPEND, 300);

        app.goToTheBackground();

        assertEquals(Collections.singletonList(300000L), Handler.delays);
    }

    @Test
    public void resumeAfterImmediateWaitsForItsOwnDelay() {
        install("first", CodePushInstallMode.IMMEDIATE, 0);
        install("second", CodePushInstallMode.ON_NEXT_RESUME, 300);

        assertFalse(restartsWhenTheUserComesBack());
    }

    @Test
    public void nextRestartAfterResumeDoesNotRestartTheApp() {
        install("first", CodePushInstallMode.ON_NEXT_RESUME, 0);
        install("second", CodePushInstallMode.ON_NEXT_RESTART, 0);

        assertFalse(restartsWhenTheUserComesBack());
    }

    @Test
    public void oneInstallWithResumeRestartsTheApp() {
        install("first", CodePushInstallMode.ON_NEXT_RESUME, 0);

        assertTrue(restartsWhenTheUserComesBack());
    }

    @Test
    public void oneInstallWithSuspendRestartsTheAppWhenTheTimerDidNotRun() {
        install("first", CodePushInstallMode.ON_NEXT_SUSPEND, 0);

        assertTrue(restartsWhenTheUserComesBack());
    }

    @Test
    public void anImmediateInstallRestartsTheAppWhateverTheDelay() {
        install("first", CodePushInstallMode.IMMEDIATE, 300);

        assertTrue(restartsWhenTheUserComesBack());
    }

    @Test
    public void anInstallInTheBackgroundIsAppliedOnResume() {
        app.goToTheBackground();
        install("first", CodePushInstallMode.ON_NEXT_RESUME, 0);
        app.comeBack();

        assertEquals(1, app.restarts);
    }

    @Test
    public void anInstallInTheBackgroundAlsoWaitsForItsDelay() {
        app.goToTheBackground();
        install("first", CodePushInstallMode.ON_NEXT_RESUME, 300);
        app.comeBack();

        assertEquals(0, app.restarts);
    }

    @Test
    public void suspendInTheBackgroundWaitsForTheRestOfItsDelay() throws InterruptedException {
        app.goToTheBackground();
        Thread.sleep(30);
        install("first", CodePushInstallMode.ON_NEXT_SUSPEND, 300);

        assertEquals(1, Handler.delays.size());
        assertTrue("" + Handler.delays, Handler.delays.get(0) <= 300000 - 30);
        assertEquals(300000, Handler.delays.get(0), 10000);
    }

    // The dialog pauses the activity, which is still visible behind it.
    @Test
    public void aPermissionDialogIsNotTheBackgroundForResume() {
        openTheApp();
        openADialog();
        install("first", CodePushInstallMode.ON_NEXT_RESUME, 0);
        closeTheDialog();
        assertEquals(0, app.restarts);

        leaveTheApp();
        app.comeBack();
        assertEquals(1, app.restarts);
    }

    @Test
    public void aPermissionDialogIsNotTheBackgroundForSuspend() {
        openTheApp();
        openADialog();
        install("first", CodePushInstallMode.ON_NEXT_SUSPEND, 0);
        assertEquals(Collections.emptyList(), Handler.delays);

        closeTheDialog();
        leaveTheApp();
        assertEquals(Collections.singletonList(0L), Handler.delays);
    }

    // A native app can create the library when its activity is on the screen already.
    @Test
    public void aPermissionDialogIsNotTheBackgroundWhenTheLibraryStartedLate() {
        openADialog();
        install("first", CodePushInstallMode.ON_NEXT_RESUME, 0);
        app.comeBack();

        assertEquals(0, app.restarts);
    }

    @Test
    public void anInstallAfterTheUserReallyLeftIsAppliedOnResume() {
        openTheApp();
        leaveTheApp();
        install("first", CodePushInstallMode.ON_NEXT_RESUME, 0);
        app.comeBack();

        assertEquals(1, app.restarts);
    }

    // For example a push message starts the app without a screen.
    @Test
    public void aStartInTheBackgroundCountsFromTheStart() {
        app.createModule(LifecycleState.BEFORE_CREATE);
        install("first", CodePushInstallMode.ON_NEXT_SUSPEND, 300);
        assertEquals(1, Handler.delays.size());

        install("second", CodePushInstallMode.ON_NEXT_RESUME, 0);
        app.comeBack();
        assertEquals(1, app.restarts);
    }

    // The module of a normal start is also older than the first screen.
    @Test
    public void aNormalStartIsNotTheBackground() {
        app.createModule(LifecycleState.BEFORE_CREATE);
        app.comeBack();
        install("first", CodePushInstallMode.ON_NEXT_SUSPEND, 0);
        install("second", CodePushInstallMode.ON_NEXT_RESUME, 0);
        app.comeBack();

        assertEquals(Collections.emptyList(), Handler.delays);
        assertEquals(0, app.restarts);
    }

    // The app reloads in the background while the old module still installs an update.
    @Test
    public void aModuleThatIsGoneDoesNotRestartTheApp() {
        app.manager = new CodePushUpdateManager(files.getRoot().getPath()) {
            @Override
            public void installPackage(JSONObject updatePackage, boolean removePendingUpdate) {
                super.installPackage(updatePackage, removePendingUpdate);
                app.module.invalidate();
            }
        };
        app.createModule();
        app.goToTheBackground();
        install("first", CodePushInstallMode.ON_NEXT_SUSPEND, 0);
        if (Handler.lastRunnable != null) {
            Handler.lastRunnable.run();
        }

        assertEquals(0, app.restarts);
    }

    @Test
    public void aModuleThatIsGoneGetsNoEvents() {
        app.module.invalidate();

        assertNull(app.reactContext.listener);
    }

    @Test
    public void theTimerRestartsTheAppOnlyInTheBackground() {
        app.goToTheBackground();
        install("first", CodePushInstallMode.ON_NEXT_SUSPEND, 300);
        app.comeBack();
        Handler.lastRunnable.run();
        assertEquals(0, app.restarts);

        app.goToTheBackground();
        Handler.lastRunnable.run();
        assertEquals(1, app.restarts);
    }

    // Below Android 11 nobody knows that the system ended the process. The update did not crash.
    @Test
    public void anUpdateThatStartedInTheBackgroundStaysWhenTheSystemEndsTheProcess() throws IOException {
        app.download("first");
        app.goToTheBackground();
        install("first", CodePushInstallMode.ON_NEXT_SUSPEND, 0);
        app.codePush.initializeUpdateAfterRestart();

        app.startAgain();

        assertFalse(app.settings.isFailedHash("first"));
        assertTrue(app.codePush.didUpdate());
    }

    // No event of the activity comes after a restart in the running app.
    @Test
    public void anUpdateThatCrashesAfterARestartOnTheScreenIsRolledBack() throws IOException {
        app.download("first");
        app.context.activityEvents.onActivityResumed(null);
        install("first", CodePushInstallMode.IMMEDIATE, 0);
        app.codePush.initializeUpdateAfterRestart();

        app.startAgain();

        assertTrue(app.settings.isFailedHash("first"));
    }

    @Test
    public void aStayInTheBackgroundThatEndedBeforeTheInstallDoesNotCount() {
        app.goToTheBackground();
        app.comeBack();
        install("first", CodePushInstallMode.ON_NEXT_RESUME, 0);
        app.comeBack();

        assertEquals(0, app.restarts);
    }

    private void openTheApp() {
        app.context.activityEvents.onActivityStarted(activity);
        app.context.activityEvents.onActivityResumed(activity);
        app.comeBack();
    }

    private void openADialog() {
        app.context.activityEvents.onActivityPaused(activity);
        app.goToTheBackground();
    }

    private void closeTheDialog() {
        app.context.activityEvents.onActivityResumed(activity);
        app.comeBack();
    }

    private void leaveTheApp() {
        openADialog();
        app.context.activityEvents.onActivityStopped(activity);
    }

    private void install(String hash, CodePushInstallMode mode, int minimumBackgroundDuration) {
        assertTrue(app.install(hash, mode, minimumBackgroundDuration).isResolved);
    }

    private boolean restartsWhenTheUserComesBack() {
        app.goToTheBackground();
        app.comeBack();
        return app.restarts > 0;
    }
}
