package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.facebook.react.bridge.ReadableMap;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class NotifyReadyTest {
    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private final FakePromise promise = new FakePromise();
    private FakeAppContext context;
    private SettingsManager settings;
    private CodePush codePush;
    private CodePushNativeModule module;
    private boolean isBridgeless = true;

    @Before
    public void startTheApp() {
        context = new FakeAppContext(files.getRoot());
        settings = new SettingsManager(context);
        CodePush.overrideAppVersion("1.0.0");
        codePush = new CodePush("key", context);
        CodePush.getJSBundleFile();
        createModule();
    }

    private void createModule() {
        FakeReactContext reactContext = new FakeReactContext(context);
        reactContext.isBridgeless = isBridgeless;
        module = new CodePushNativeModule(reactContext, codePush,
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

    // An app that reloads the old bundle for a pending update would otherwise reload for ever.
    @Test
    public void aWaitingUpdateIsNotShownAsPendingAfterTheOldBundleConfirmed() throws IOException {
        installUpdate();
        assertTrue(metadata(CodePushUpdateState.LATEST).getBoolean("isPending"));

        module.notifyApplicationReady(promise.create());

        assertFalse(metadata(CodePushUpdateState.LATEST).getBoolean("isPending"));
        assertNull(metadata(CodePushUpdateState.PENDING));
        // As before the record was kept, and as on iOS.
        assertEquals("new", metadata(CodePushUpdateState.RUNNING).getString("packageHash"));
    }

    @Test
    public void aNewInstallIsShownAsPendingAgain() throws IOException {
        installUpdate();
        module.notifyApplicationReady(promise.create());

        installUpdate();

        assertTrue(metadata(CodePushUpdateState.LATEST).getBoolean("isPending"));
    }

    // On the Old Architecture the new JavaScript can run before the call that restarts the app returns.
    @Test
    public void anUpdateThatIsConfirmedDuringTheRestartStays() throws Exception {
        installUpdate();

        codePush.restartIntoUpdate(bundleFile -> module.notifyApplicationReady(promise.create()));
        startTheProcessAgain();

        assertNull(settings.getPendingUpdate());
        assertFalse(settings.isFailedHash("new"));
    }

    // restartApp() in an update that is not confirmed yet rolls it back. Its files are gone then.
    @Test
    public void aRestartAfterARollbackGetsTheBundleOfTheAppBefore() throws Exception {
        installUpdate();
        codePush.initializeUpdateAfterRestart();
        context.activityEvents.onActivityCreated(null, null);
        List<String> bundleFiles = new ArrayList<>();

        codePush.restartIntoUpdate(bundleFiles::add);

        assertTrue(settings.isFailedHash("new"));
        assertEquals(Collections.singletonList("assets://index.android.bundle"), bundleFiles);
    }

    // The restart runs on another thread than this call, so the update can be marked as loading before it.
    @Test
    public void theOldBundleDoesNotConfirmTheUpdateThatStarts() throws IOException {
        installUpdate();

        module.restartApp(true, new FakePromise().create());
        codePush.initializeUpdateAfterRestart();
        module.notifyApplicationReady(promise.create());

        assertTrue(promise.isResolved);
        assertTrue(settings.getPendingUpdate().optBoolean("isLoading"));
    }

    @Test
    public void theModuleOfTheNewBundleConfirmsTheUpdateThatStarts() throws IOException {
        installUpdate();
        module.restartApp(true, new FakePromise().create());
        codePush.initializeUpdateAfterRestart();

        createModule();
        module.notifyApplicationReady(promise.create());

        assertNull(settings.getPendingUpdate());
    }

    // Without an activity nothing restarts, so the old bundle goes on.
    @Test
    public void aRestartThatDoesNotHappenKeepsTheMarkOfTheOldBundle() throws IOException {
        isBridgeless = false;
        createModule();
        installUpdate();

        module.restartApp(true, new FakePromise().create());
        module.notifyApplicationReady(promise.create());

        assertTrue(settings.isConfirmedBeforeLoading());
    }

    @Test
    public void aRestartThatFailsLeavesTheUpdateWaiting() throws IOException {
        installUpdate();

        assertThrows(IllegalStateException.class, () -> codePush.restartIntoUpdate(bundleFile -> {
            throw new IllegalStateException();
        }));

        assertTrue(settings.isPendingUpdate("new"));
        assertFalse(codePush.didUpdate());
    }

    @Test
    public void aCrashedUpdateIsRolledBackAlsoAfterAStartThatCouldNotReadIt() throws IOException {
        installUpdate();
        codePush.initializeUpdateAfterRestart();
        context.activityEvents.onActivityCreated(null, null);
        File metadata = new File(files.getRoot(), "CodePush/new/app.json");
        File away = new File(files.getRoot(), "away.json");
        assertTrue(metadata.renameTo(away));
        codePush.initializeUpdateAfterRestart();
        assertTrue(away.renameTo(metadata));

        codePush.initializeUpdateAfterRestart();

        assertTrue(settings.isFailedHash("new"));
    }

    @Test
    public void aWaitingUpdateIsStillRolledBackWhenItsFirstStartCrashes() throws IOException {
        installUpdate();
        module.notifyApplicationReady(promise.create());

        codePush.initializeUpdateAfterRestart();
        context.activityEvents.onActivityCreated(null, null);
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
        assertTrue(settings.retryInterruptedUpdate(ProcessExit.Cause.ENDED_FROM_OUTSIDE));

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

    private ReadableMap metadata(CodePushUpdateState state) {
        FakePromise answer = new FakePromise();
        module.getUpdateMetadata(state.getValue(), answer.create());
        assertTrue(answer.isResolved);
        return (ReadableMap) answer.value;
    }

    private void startTheProcessAgain() {
        codePush.invalidateCurrentInstance();
        codePush = new CodePush("key", context);
    }

    private void installUpdate() throws IOException {
        write("CodePush/codepush.json", "{\"currentPackage\":\"new\"}");
        write("CodePush/new/index.android.bundle", "bundle");
        write("CodePush/new/app.json", "{\"packageHash\":\"new\",\"appVersion\":\"1.0.0\",\"binaryModifiedTime\":\"1\"}");
        settings.savePendingUpdate("new", false);
    }

    private void write(String path, String content) throws IOException {
        File file = new File(files.getRoot(), path);
        file.getParentFile().mkdirs();
        Files.write(file.toPath(), content.getBytes());
    }
}
