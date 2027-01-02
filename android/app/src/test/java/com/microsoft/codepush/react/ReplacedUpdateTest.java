package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;

// The update "a" runs, "b" waits for a restart, and the server goes back to "a". Then "a" is the current update
// and also the one to go back to.
public class ReplacedUpdateTest {
    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private RunningApp app;

    @Before
    public void installAAgainWhileBWaits() throws IOException {
        app = new RunningApp(files.getRoot());
        install("a");
        startAgain();
        confirm();
        install("b");
        install("a");
    }

    @After
    public void stopTheApp() {
        app.stop();
    }

    @Test
    public void theRunningUpdateStaysWhenTheNextOneIsInstalled() throws IOException {
        install("c");

        assertTrue(isOnTheDisk("a"));
        assertFalse(isOnTheDisk("b"));
    }

    @Test
    public void theRunningUpdateStaysAfterARestartToo() throws IOException {
        startAgain();
        confirm();
        install("c");

        assertTrue(isOnTheDisk("a"));
    }

    @Test
    public void aCrashOfTheNextUpdateGoesBackToTheRunningOne() throws IOException {
        startAgain();
        confirm();
        install("c");
        startUntilTheRollback();

        assertTrue(app.settings.isFailedHash("c"));
        assertRuns("a");
    }

    // There is no other update to go back to, and an update that is rolled back does not start again.
    @Test
    public void aRollbackOfTheUpdateItselfGoesBackToTheBundleInTheApp() {
        startUntilTheRollback();

        assertTrue(app.settings.isFailedHash("a"));
        assertEquals("assets://index.android.bundle", bundle());
        assertNull(app.manager.getCurrentPackageHash());
        assertNull(app.manager.getPreviousPackageHash());
        assertFalse(isOnTheDisk("a"));
    }

    private void install(String hash) throws IOException {
        app.download(hash);
        app.install(hash, CodePushInstallMode.ON_NEXT_RESTART, 0);
    }

    private void startAgain() {
        app.startAgain();
        bundle();
    }

    private void startUntilTheRollback() {
        for (int start = 0; start < 6; start++) {
            startAgain();
        }
    }

    private void confirm() {
        app.module.notifyApplicationReady(new FakePromise().create());
    }

    private boolean isOnTheDisk(String hash) {
        return new File(files.getRoot(), "CodePush/" + hash + "/index.android.bundle").exists();
    }

    private void assertRuns(String hash) {
        assertEquals(new File(files.getRoot(), "CodePush/" + hash + "/index.android.bundle").getPath(), bundle());
    }

    private String bundle() {
        return app.codePush.getJSBundleFileInternal("index.android.bundle");
    }
}
