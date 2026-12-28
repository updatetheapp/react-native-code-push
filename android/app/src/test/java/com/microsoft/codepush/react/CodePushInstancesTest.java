package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.res.Resources;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

public class CodePushInstancesTest {
    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private Context context;
    private SettingsManager settings;

    @Before
    public void installPendingUpdate() throws IOException {
        write("CodePush/codepush.json", "{\"currentPackage\":\"new\"}");
        write("CodePush/new/app.json", "{\"packageHash\":\"new\",\"appVersion\":\"1.0.0\",\"binaryModifiedTime\":\"1\"}");
        context = new AppContext(files.getRoot());
        settings = new SettingsManager(context);
        settings.savePendingUpdate("new", false);
        CodePush.overrideAppVersion("1.0.0");
    }

    @Test
    public void onlyTheFirstInstanceRegistersTheStartOfAnUpdate() {
        CodePush first = new CodePush("key", context);
        first.invalidateCurrentInstance();
        settings.savePendingUpdate("new", false);

        CodePush used = new CodePush("key", context);
        CodePush extra = new CodePush("key", context);

        assertTrue(used.didUpdate());
        assertFalse(extra.didUpdate());
        assertFalse(extra.needToReportRollback());
        assertEquals(0, settings.getFailedUpdates().length());
    }

    private void write(String path, String content) throws IOException {
        File file = new File(files.getRoot(), path);
        file.getParentFile().mkdirs();
        Files.write(file.toPath(), content.getBytes());
    }

    private static class AppContext extends ContextWrapper {
        private final File filesDir;
        private final SharedPreferences preferences = new FakePreferences().create();

        AppContext(File filesDir) {
            super(null);
            this.filesDir = filesDir;
        }

        @Override
        public Context getApplicationContext() {
            return this;
        }

        @Override
        public File getFilesDir() {
            return filesDir;
        }

        @Override
        public String getPackageName() {
            return "app";
        }

        @Override
        public SharedPreferences getSharedPreferences(String name, int mode) {
            return preferences;
        }

        @Override
        public Resources getResources() {
            return new Resources(null, null, null) {
                @Override
                public String getString(int id) {
                    return "1";
                }
            };
        }
    }
}
