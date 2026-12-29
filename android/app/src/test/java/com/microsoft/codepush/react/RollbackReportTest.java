package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.facebook.react.bridge.JavaOnlyMap;
import com.facebook.react.bridge.ReadableMap;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class RollbackReportTest {
    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private RunningApp app;

    @Before
    public void rollBackAnUpdate() throws IOException {
        app = new RunningApp(files.getRoot());
        // The version of the app is reported already.
        app.module.recordStatusReported(JavaOnlyMap.of("appVersion", "1.0.0"));
        app.download("broken");
        app.install("broken", CodePushInstallMode.ON_NEXT_RESTART, 0);
        app.codePush.initializeUpdateAfterRestart();
        app.settings.setLoadingUpdateHadScreen();
        app.startAgain();
        CodePush.getJSBundleFile();
        assertTrue(app.settings.isFailedHash("broken"));
    }

    @After
    public void stopTheApp() {
        app.stop();
    }

    @Test
    public void theReportSurvivesTheEndOfTheProcess() {
        app.startAgain();
        CodePush.getJSBundleFile();

        assertBroken(statusReport());
    }

    @Test
    public void aReportThatWasNotSentComesAgainInTheNextProcess() {
        assertBroken(statusReport());

        app.startAgain();
        CodePush.getJSBundleFile();

        assertBroken(statusReport());
    }

    @Test
    public void aFailedReportComesAgainWhileTheBundleOfTheAppRuns() {
        app.module.saveStatusReportForRetry(statusReport());

        assertBroken(statusReport());
    }

    // rollbackRetryOptions counts the rollbacks, not the attempts to report one.
    @Test
    public void theRollbackCountsOnceHoweverOftenItIsReported() {
        app.module.setLatestRollbackInfo("broken", new FakePromise().create());
        app.module.setLatestRollbackInfo("broken", new FakePromise().create());

        assertEquals("broken", app.settings.getLatestRollbackInfo().optString("packageHash"));
        assertEquals(1, app.settings.getLatestRollbackInfo().optInt("count"));
    }

    // The report of a first run exists only in that process.
    @Test
    public void theFirstRunOfAnUpdateIsReportedBeforeAnOlderRollback() throws IOException {
        app.download("good");
        app.install("good", CodePushInstallMode.ON_NEXT_RESTART, 0);
        app.startAgain();
        CodePush.getJSBundleFile();

        ReadableMap report = statusReport();

        assertEquals("DeploymentSucceeded", report.getString("status"));
        app.module.recordStatusReported(report);
        assertBroken(statusReport());
    }

    @Test
    public void oneProcessGetsTheReportOnlyOnce() {
        assertBroken(statusReport());

        assertNull(statusReport());
    }

    @Test
    public void aSentReportIsGone() {
        app.module.recordStatusReported(statusReport());

        app.startAgain();
        CodePush.getJSBundleFile();

        assertNull(statusReport());
    }

    // For example a server that does not know the deployment any more. It refuses the report each time.
    @Test
    public void aRefusedReportDoesNotBlockTheReportOfTheAppVersion() {
        CodePush.overrideAppVersion("1.1.0");
        app.module.saveStatusReportForRetry(statusReport());

        assertEquals("1.1.0", statusReport().getString("appVersion"));

        // Also in the next process, where the user may not come back to the app.
        app.startAgain();
        CodePush.getJSBundleFile();
        ReadableMap report = statusReport();
        assertEquals("1.1.0", report.getString("appVersion"));
        app.module.recordStatusReported(report);
        assertBroken(statusReport());
    }

    @Test
    public void twoRefusedReportsTakeTurns() throws IOException {
        rollBack("second");

        List<String> sent = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            ReadableMap report = statusReport();
            sent.add(report.getMap("package").getString("packageHash"));
            app.module.saveStatusReportForRetry(report);
            startTheAppAgain();
        }

        assertEquals(Arrays.asList("broken", "second", "broken", "second"), sent);
    }

    // For example an app without a deployment key: the report of its version fails each time.
    @Test
    public void aRefusedReportOfTheAppVersionDoesNotBlockARollback() {
        CodePush.overrideAppVersion("1.1.0");
        List<Boolean> isRollback = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            ReadableMap report = statusReport();
            isRollback.add(report.hasKey("package"));
            app.module.saveStatusReportForRetry(report);
            startTheAppAgain();
        }

        assertEquals(Arrays.asList(true, false, true, false), isRollback);
    }

    // The process ends before the new rollback is reported.
    @Test
    public void aNewRollbackGoesFirstAfterARefusedReport() throws IOException {
        app.module.saveStatusReportForRetry(statusReport());
        rollBack("second");
        CodePush.overrideAppVersion("1.1.0");
        startTheAppAgain();

        assertTrue(statusReport().hasKey("package"));
    }

    private void rollBack(String hash) throws IOException {
        app.download(hash);
        app.install(hash, CodePushInstallMode.ON_NEXT_RESTART, 0);
        app.codePush.initializeUpdateAfterRestart();
        app.settings.setLoadingUpdateHadScreen();
        startTheAppAgain();
        assertTrue(app.settings.isFailedHash(hash));
    }

    private void startTheAppAgain() {
        app.startAgain();
        CodePush.getJSBundleFile();
    }

    private void assertBroken(ReadableMap report) {
        assertNotNull(report);
        assertEquals("DeploymentFailed", report.getString("status"));
        assertEquals("broken", report.getMap("package").getString("packageHash"));
    }

    // Null when there is nothing to report.
    private ReadableMap statusReport() {
        FakePromise promise = new FakePromise();
        app.module.getNewStatusReport(promise.create());
        assertTrue(promise.isResolved);
        return promise.value instanceof ReadableMap ? (ReadableMap) promise.value : null;
    }
}
