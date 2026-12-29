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
import java.nio.file.Files;

public class NotifyReadyTest {
    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private final FakePromise promise = new FakePromise();
    private FakeAppContext context;
    private SettingsManager settings;
    private CodePush codePush;
    private CodePushNativeModule module;

    @Before
    public void startTheApp() {
        context = new FakeAppContext(files.getRoot());
        settings = new SettingsManager(context);
        CodePush.overrideAppVersion("1.0.0");
        codePush = new CodePush("key", context);
        module = new CodePushNativeModule(new FakeReactContext(context), codePush,
                new CodePushUpdateManager(files.getRoot().getPath()), new CodePushTelemetryManager(context), settings);
    }

    @After
    public void resetTheStaticState() {
        codePush.setNeedToReportRollback(false);
        codePush.invalidateCurrentInstance();
    }

    @Test
    public void theOldBundleDoesNotConfirmAWaitingUpdate() throws IOException {
        installUpdate();

        module.notifyApplicationReady(promise.create());

        assertTrue(promise.isResolved);
        assertTrue(settings.isPendingUpdate("new"));
    }

    @Test
    public void aWaitingUpdateIsStillRolledBackWhenItsFirstStartCrashes() throws IOException {
        installUpdate();
        module.notifyApplicationReady(promise.create());

        codePush.initializeUpdateAfterRestart();
        codePush.initializeUpdateAfterRestart();

        assertTrue(settings.isFailedHash("new"));
    }

    @Test
    public void theUpdateItselfIsConfirmed() throws IOException {
        installUpdate();
        codePush.initializeUpdateAfterRestart();

        module.notifyApplicationReady(promise.create());
        codePush.initializeUpdateAfterRestart();

        assertNull(settings.getPendingUpdate());
        assertEquals(0, settings.getFailedUpdates().length());
    }

    // For example a start by a push message. No activity event comes, but the update runs.
    @Test
    public void anUpdateThatStartsWithoutAScreenIsConfirmed() throws IOException {
        installUpdate();
        startTheProcessAgain();

        module.notifyApplicationReady(promise.create());
        startTheProcessAgain();

        assertNull(settings.getPendingUpdate());
        assertEquals(0, settings.getFailedUpdates().length());
    }

    @Test
    public void anUpdateIsConfirmedInTheStartAfterOneWithoutAScreen() throws IOException {
        installUpdate();
        startTheProcessAgain();
        // Android ended the process before the update was confirmed. It did not crash.
        assertTrue(settings.retryInterruptedUpdate(false));

        module.notifyApplicationReady(promise.create());

        assertNull(settings.getPendingUpdate());
    }

    // Otherwise an app that calls restartApp(true) at each start would restart for ever.
    @Test
    public void anUpdateWithoutItsFilesDoesNotStayPending() throws IOException {
        installUpdate();
        assertTrue(new File(files.getRoot(), "CodePush/new/app.json").delete());

        codePush.initializeUpdateAfterRestart();
        module.notifyApplicationReady(promise.create());

        assertFalse(settings.isPendingUpdate(null));
    }

    private void startTheProcessAgain() {
        codePush.invalidateCurrentInstance();
        codePush = new CodePush("key", context);
    }

    private void installUpdate() throws IOException {
        write("CodePush/codepush.json", "{\"currentPackage\":\"new\"}");
        write("CodePush/new/app.json", "{\"packageHash\":\"new\",\"appVersion\":\"1.0.0\",\"binaryModifiedTime\":\"1\"}");
        settings.savePendingUpdate("new", false);
    }

    private void write(String path, String content) throws IOException {
        File file = new File(files.getRoot(), path);
        file.getParentFile().mkdirs();
        Files.write(file.toPath(), content.getBytes());
    }
}
