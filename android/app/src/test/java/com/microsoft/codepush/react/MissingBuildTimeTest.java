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

// An app with a downloaded update, whose new version lost the string CODE_PUSH_APK_BUILD_TIME.
public class MissingBuildTimeTest {
    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private FakeAppContext context;
    private SettingsManager settings;
    private CodePush codePush;

    @Before
    public void downloadAnUpdate() throws IOException {
        write("CodePush/codepush.json", "{\"currentPackage\":\"new\"}");
        write("CodePush/new/index.android.bundle", "bundle");
        write("CodePush/new/app.json", "{\"packageHash\":\"new\",\"appVersion\":\"1.0.0\",\"binaryModifiedTime\":\"1\"}");
        context = new FakeAppContext(files.getRoot());
        settings = new SettingsManager(context);
        CodePush.overrideAppVersion("1.0.0");
    }

    @After
    public void resetTheStaticState() {
        if (codePush != null) {
            codePush.setNeedToReportRollback(false);
            codePush.invalidateCurrentInstance();
        }
    }

    @Test
    public void theAppStartsWithItsOwnBundle() {
        context.buildTime = null;

        codePush = new CodePush("key", context);

        assertEquals("assets://index.android.bundle", CodePush.getJSBundleFile());
        assertFalse(new File(files.getRoot(), "CodePush").exists());
    }

    @Test
    public void theAppStartsWithItsOwnBundleWhenTheUpdateIsPending() {
        settings.savePendingUpdate("new", false);
        context.buildTime = null;

        codePush = new CodePush("key", context);

        assertEquals("assets://index.android.bundle", CodePush.getJSBundleFile());
        assertFalse(codePush.didUpdate());
        assertNull(settings.getPendingUpdate());
        assertEquals(0, settings.getFailedUpdates().length());
    }

    @Test
    public void withTheBuildTimeTheUpdateRuns() {
        codePush = new CodePush("key", context);

        assertTrue(CodePush.getJSBundleFile().endsWith("/CodePush/new/index.android.bundle"));
    }

    private void write(String path, String content) throws IOException {
        File file = new File(files.getRoot(), path);
        file.getParentFile().mkdirs();
        Files.write(file.toPath(), content.getBytes());
    }
}
