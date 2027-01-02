package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;

import com.facebook.react.bridge.JavaOnlyMap;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class DownloadProgressTest {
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

    @Test
    public void theLastEventArrives() {
        download(false);

        assertEquals(1, app.reactContext.events.size());
    }

    @Test
    public void aReactInstanceThatIsGoneGetsNoEvent() {
        download(true);

        assertEquals(0, app.reactContext.events.size());
    }

    // The frame of the UI thread can come after the end of the download.
    @Test
    public void anOlderNumberDoesNotFollowTheEnd() {
        List<Boolean> events = new ArrayList<>();
        DownloadProgressEventDispatcher dispatcher = new DownloadProgressEventDispatcher(
                progress -> events.add(progress.isCompleted()));

        dispatcher.dispatch(new DownloadProgress(10, 4));
        dispatcher.dispatch(new DownloadProgress(10, 10));
        dispatcher.dispatch(new DownloadProgress(10, 7));
        dispatcher.dispatch(new DownloadProgress(10, 10));

        assertEquals(Arrays.asList(false, true), events);
    }

    private void download(boolean reloadBeforeTheEnd) {
        app.manager = new CodePushUpdateManager(files.getRoot().getPath()) {
            @Override
            public String downloadPackage(JSONObject updatePackage, String expectedBundleFileName,
                                          DownloadProgressCallback progressCallback, String stringPublicKey) {
                if (reloadBeforeTheEnd) {
                    app.module.invalidate();
                }
                progressCallback.call(new DownloadProgress(10, 10));
                return null;
            }
        };
        app.createModule();
        app.module.downloadUpdate(JavaOnlyMap.of("packageHash", "new"), true, new FakePromise().create());
    }
}
