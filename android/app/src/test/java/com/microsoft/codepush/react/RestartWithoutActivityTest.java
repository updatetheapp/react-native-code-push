package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class RestartWithoutActivityTest {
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

    // The Old Architecture without an activity: nothing can restart.
    @Test
    public void aRestartThatCannotRunDoesNotBlockTheNextOne() {
        app.module.restartApp(false, new FakePromise().create());
        app.module.restartApp(false, new FakePromise().create());

        assertEquals(2, app.restarts);
    }
}
