package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.os.Handler;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;

// The update "b" is installed after "a", and its bundle is not there any more.
public class MissingBundleTest {
    private static final String BUNDLE_IN_THE_APP = "assets://index.android.bundle";

    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private final FakeReactHost host = new FakeReactHost();
    private int reloads = 0;
    private RunningApp app;

    @Before
    public void installTwoUpdates() throws IOException {
        Handler.posts.clear();
        host.onReload = () -> reloads++;
        app = new RunningApp(files.getRoot());
        app.context.reactHost = host;
        for (String hash : new String[]{"a", "b"}) {
            install(hash);
            app.startAgain();
            bundle();
            confirm();
        }
        assertRuns("b");
    }

    @After
    public void stopTheApp() {
        app.stop();
    }

    @Test
    public void theUpdateBeforeRuns() {
        remove("b");

        app.startAgain();

        assertRuns("a");
        assertFalse(app.codePush.didUpdate());
    }

    @Test
    public void anEmptyBundleIsAMissingOne() throws IOException {
        app.write("CodePush/b/index.android.bundle", "");

        app.startAgain();

        assertRuns("a");
    }

    @Test
    public void theUpdateBeforeRunsWhenTheWholeFolderIsGone() {
        FileUtils.deleteDirectoryAtPath(bundleFile("b").getParent());

        app.startAgain();

        assertRuns("a");
        assertEquals("a", app.manager.getCurrentPackageHash());
    }

    // Two processes of the app find the same fault, and the other one goes back in the middle of the work of this one.
    @Test
    public void theUpdateBeforeStaysWhenAnotherProcessGoesBackToo() throws Exception {
        for (boolean isCrash : new boolean[]{false, true}) {
            for (int step = 1; step <= 12; step++) {
                String hash = "c" + step + isCrash;
                install(hash);
                app.startAgain();
                bundle();
                if (isCrash) {
                    app.settings.setLoadingUpdateHadScreen();
                } else {
                    confirm();
                    remove(hash);
                }
                Field manager = CodePush.class.getDeclaredField("mUpdateManager");
                manager.setAccessible(true);
                manager.set(app.codePush, new OtherProcessGoesBack(step, hash));
                // The same work as at a start.
                app.codePush.initializeUpdateAfterRestart();
                bundle();

                app.startAgain();
                assertRuns("b");
                assertFalse("step " + step, app.settings.isFailedHash("b"));
            }
        }
    }

    private class OtherProcessGoesBack extends CodePushUpdateManager {
        private int step;
        private final String failedHash;

        OtherProcessGoesBack(int step, String failedHash) {
            super(files.getRoot().getPath());
            this.step = step;
            this.failedHash = failedHash;
        }

        @Override
        public JSONObject getCurrentPackageInfo() {
            JSONObject info = super.getCurrentPackageInfo();
            CodePushUpdateManager other = new CodePushUpdateManager(files.getRoot().getPath());
            if (--step == 0 && failedHash.equals(other.getCurrentPackageHash())) {
                other.rollbackPackage();
            }
            return info;
        }
    }

    // The next install must not take the running update for one that only waits.
    @Test
    public void aRestartThatFailsAfterTheLossKeepsTheRunningUpdate() throws Exception {
        install("c");
        remove("c");

        assertThrows(IllegalAccessException.class, () -> app.codePush.restartIntoUpdate(bundleFile -> {
            throw new IllegalAccessException();
        }));
        assertNull(app.settings.getPendingUpdate());
        install("d");

        assertTrue(bundleFile("b").exists());
    }

    @Test
    public void theBundleInTheAppRunsWhenTheUpdateBeforeHasNoneEither() {
        remove("a");
        remove("b");

        app.startAgain();

        assertEquals(BUNDLE_IN_THE_APP, bundle());
        assertNull(app.manager.getCurrentPackageHash());
    }

    @Test
    public void theUpdateCanComeAgain() throws IOException {
        remove("b");
        app.startAgain();
        bundle();

        assertFalse(app.settings.isFailedHash("b"));
        install("b");
        app.startAgain();

        assertRuns("b");
        assertTrue(app.codePush.didUpdate());
    }

    // The start before ended with a crash or was closed, and the update did not confirm.
    @Test
    public void anUpdateThatDidNotConfirmIsNotBlocked() throws IOException {
        for (boolean isZip : new boolean[]{true, false}) {
            install("c");
            if (isZip) {
                app.write("CodePush/c/app.json", "{\"packageHash\":\"c\",\"appVersion\":\"1.0.0\",\"binaryModifiedTime\":\"1\","
                        + "\"bundlePath\":\"index.android.bundle\"}");
            }
            app.startAgain();
            bundle();
            remove("c");
            app.startAgain();
            bundle();
            app.startAgain();

            assertRuns("b");
            assertFalse("zip: " + isZip, app.settings.isFailedHash("c"));
            assertNull(app.settings.getPendingUpdate());
        }
    }

    @Test
    public void nothingIsDeletedWhileThePhoneIsLocked() throws IOException {
        File away = new File(files.getRoot(), "away");
        assertTrue(bundleFile("b").renameTo(away));
        app.isStorageUnlocked = false;
        app.startAgain();

        assertEquals(BUNDLE_IN_THE_APP, bundle());

        assertTrue(away.renameTo(bundleFile("b")));
        app.isStorageUnlocked = true;
        app.startAgain();
        assertRuns("b");
    }

    @Test
    public void anUpdateThatLosesItsFileAgainRestartsTheAppOnlyOnce() throws IOException {
        remove("b");
        app.startAgain();
        bundle();

        for (int i = 0; i < 5; i++) {
            install("b");
            remove("b");
            restart();
        }

        assertEquals(1, reloads);
        assertRuns("a");
    }

    @Test
    public void afterTheLossTheGoodUpdateStillRestartsTheApp() throws IOException {
        remove("b");
        app.startAgain();
        bundle();

        install("b");
        restart();

        assertEquals(1, reloads);
        assertRuns("b");
    }

    private void install(String hash) throws IOException {
        app.download(hash);
        app.install(hash, CodePushInstallMode.ON_NEXT_RESTART, 0);
    }

    private void restart() {
        app.createModule();
        app.reactContext.isBridgeless = true;
        app.module.restartApp(false, new FakePromise().create());
        Handler.runMainThread();
    }

    private void confirm() {
        app.module.notifyApplicationReady(new FakePromise().create());
    }

    private void remove(String hash) {
        assertTrue(bundleFile(hash).delete());
    }

    private File bundleFile(String hash) {
        return new File(files.getRoot(), "CodePush/" + hash + "/index.android.bundle");
    }

    private void assertRuns(String hash) {
        assertEquals(bundleFile(hash).getPath(), bundle());
    }

    private String bundle() {
        return app.codePush.getJSBundleFileInternal("index.android.bundle");
    }
}
