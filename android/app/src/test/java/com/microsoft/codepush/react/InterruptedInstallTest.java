package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;

public class InterruptedInstallTest {
    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private RunningApp app;

    @Before
    public void startTheApp() {
        app = new RunningApp(files.getRoot());
    }

    @After
    public void stopTheApp() {
        app.stop();
    }

    // Not an exception, so that no code of the library runs after it.
    private static class ProcessDied extends Error {
    }

    @Test
    public void anUpdateIsRolledBackWhenTheProcessDiedAtTheEndOfItsInstall() throws IOException {
        app.download("broken");
        app.manager = new CodePushUpdateManager(files.getRoot().getPath()) {
            @Override
            public void installPackage(JSONObject updatePackage, boolean removePendingUpdate) {
                super.installPackage(updatePackage, removePendingUpdate);
                throw new ProcessDied();
            }
        };
        app.createModule();
        installUntilTheProcessDies("broken");

        app.startAgain();
        app.settings.setLoadingUpdateHadScreen();
        app.startAgain();

        assertTrue(app.settings.isFailedHash("broken"));
    }

    @Test
    public void aWaitingUpdateStaysProtectedWhenTheProcessDiedAtTheStartOfTheNextInstall() throws IOException {
        app.download("waiting");
        app.download("next");
        app.install("waiting", CodePushInstallMode.ON_NEXT_RESTART, 0);
        dieBeforeAnInstall();
        installUntilTheProcessDies("next");

        app.startAgain();

        assertTrue(app.codePush.didUpdate());
        assertEquals("waiting", app.settings.getPendingUpdate().optString("hash"));
        assertTrue(app.settings.getPendingUpdate().optBoolean("isLoading"));
    }

    @Test
    public void anUpdateThatWasNeverInstalledLeavesNothing() throws IOException {
        app.download("next");
        dieBeforeAnInstall();
        installUntilTheProcessDies("next");

        app.startAgain();

        assertFalse(app.codePush.didUpdate());
        assertNull(app.settings.getPendingUpdate());
        assertEquals(0, app.settings.getFailedUpdates().length());
    }

    @Test
    public void aFailedInstallKeepsTheRecordOfTheRunningUpdate() throws IOException {
        app.settings.savePendingUpdate("running", true);
        app.settings.setLoadingUpdateInterrupted(true);
        app.settings.setLoadingUpdateHadScreen();
        String record = app.settings.getPendingUpdate().toString();
        // A file in the place of the folder makes the install fail.
        app.write("CodePush", "");

        FakePromise promise = app.install("next", CodePushInstallMode.ON_NEXT_RESTART, 0);

        assertFalse(promise.isResolved);
        assertEquals(record, app.settings.getPendingUpdate().toString());
    }

    // The process can also end between two writes.
    @Test
    public void theWaitingUpdateIsInEachWriteOfTheRecord() {
        app.settings.savePendingUpdate("waiting", false);
        app.context.fakePreferences.writes.clear();

        app.settings.savePendingUpdateBeforeInstall("next");

        for (String record : app.context.fakePreferences.writes) {
            assertTrue(record, record.contains("waiting"));
        }
        assertEquals("next", app.settings.getPendingUpdate().optString("hash"));
    }

    @Test
    public void anUpdateThatConfirmsDuringAFailedInstallStaysConfirmed() throws IOException {
        startAnUpdate("good");
        confirmDuringAnInstall(new CodePushUnknownException("no space"));

        assertFalse(app.install("next", CodePushInstallMode.ON_NEXT_RESTART, 0).isResolved);

        assertNull(app.settings.getPendingUpdate());
    }

    @Test
    public void anUpdateThatConfirmsBeforeTheProcessDiedInAnInstallStaysConfirmed() throws IOException {
        startAnUpdate("good");
        confirmDuringAnInstall(new ProcessDied());
        installUntilTheProcessDies("next");

        app.startAgain();

        assertNull(app.settings.getPendingUpdate());
        assertFalse(app.settings.isFailedHash("good"));
    }

    // The confirmation is for the running bundle, not for the update that waits.
    @Test
    public void anUpdateThatWaitsKeepsItsRecordAfterAConfirmationInAFailedInstall() throws IOException {
        app.download("waiting");
        app.install("waiting", CodePushInstallMode.ON_NEXT_RESTART, 0);
        confirmDuringAnInstall(new CodePushUnknownException("no space"));

        assertFalse(app.install("next", CodePushInstallMode.ON_NEXT_RESTART, 0).isResolved);

        assertEquals("waiting", app.settings.getPendingUpdate().optString("hash"));
    }

    private void startAnUpdate(String hash) throws IOException {
        app.download(hash);
        app.install(hash, CodePushInstallMode.ON_NEXT_RESTART, 0);
        app.startAgain();
        app.settings.setLoadingUpdateHadScreen();
    }

    private void confirmDuringAnInstall(Throwable end) {
        app.manager = new CodePushUpdateManager(files.getRoot().getPath()) {
            @Override
            public void installPackage(JSONObject updatePackage, boolean removePendingUpdate) {
                app.module.notifyApplicationReady(new FakePromise().create());
                if (end instanceof ProcessDied) {
                    throw (ProcessDied) end;
                }
                throw (CodePushUnknownException) end;
            }
        };
        app.createModule();
    }

    private void dieBeforeAnInstall() {
        app.manager = new CodePushUpdateManager(files.getRoot().getPath()) {
            @Override
            public void installPackage(JSONObject updatePackage, boolean removePendingUpdate) {
                throw new ProcessDied();
            }
        };
        app.createModule();
    }

    private void installUntilTheProcessDies(String hash) {
        try {
            app.install(hash, CodePushInstallMode.ON_NEXT_RESTART, 0);
        } catch (ProcessDied e) {
            return;
        }
        throw new AssertionError("The process did not die");
    }
}
