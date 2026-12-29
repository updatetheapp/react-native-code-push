package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.os.Handler;

import com.facebook.react.bridge.JavaOnlyMap;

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

    private FakeReactContext reactContext;
    private CodePush codePush;
    private CodePushNativeModule module;

    @Before
    public void startTheApp() throws IOException {
        Handler.delays.clear();
        files.newFolder("CodePush");
        FakeAppContext context = new FakeAppContext(files.getRoot());
        reactContext = new FakeReactContext(context);
        CodePush.overrideAppVersion("1.0.0");
        codePush = new CodePush("key", context);
        module = new CodePushNativeModule(reactContext, codePush, new CodePushUpdateManager(files.getRoot().getPath()),
                new CodePushTelemetryManager(context), new SettingsManager(context));
    }

    @After
    public void resetTheStaticState() {
        codePush.invalidateCurrentInstance();
    }

    @Test
    public void suspendAfterResumeWaitsForItsOwnDelay() {
        install("first", CodePushInstallMode.ON_NEXT_RESUME, 0);
        install("second", CodePushInstallMode.ON_NEXT_SUSPEND, 300);

        reactContext.listener.onHostPause();

        assertEquals(Collections.singletonList(300000L), Handler.delays);
    }

    @Test
    public void theSecondSuspendUsesItsOwnDelay() {
        install("first", CodePushInstallMode.ON_NEXT_SUSPEND, 0);
        install("second", CodePushInstallMode.ON_NEXT_SUSPEND, 300);

        reactContext.listener.onHostPause();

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

    private void install(String hash, CodePushInstallMode mode, int minimumBackgroundDuration) {
        FakePromise promise = new FakePromise();
        module.installUpdate(JavaOnlyMap.of("packageHash", hash), mode.getValue(), minimumBackgroundDuration, promise.create());
        assertTrue(promise.isResolved);
    }

    private boolean restartsWhenTheUserComesBack() {
        reactContext.listener.onHostPause();
        reactContext.listener.onHostResume();
        // A restart removes the listener first.
        return reactContext.listener == null;
    }
}
