package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

import com.facebook.react.bridge.JavaOnlyMap;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;

// An exception that leaves a background task of the native module stops the app.
public class NativeModuleErrorsTest {
    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private final RuntimeException unexpected = new IllegalStateException("unexpected");
    private final FakePromise promise = new FakePromise();
    private FakeAppContext context;
    private SettingsManager settings;

    @Before
    public void setUp() {
        context = new FakeAppContext(files.getRoot());
        settings = new SettingsManager(context);
        CodePush.overrideAppVersion("1.0.0");
    }

    @Test
    public void aDownloadWithoutAHashRejects() {
        CodePushUpdateManager manager = new CodePushUpdateManager(files.getRoot().getPath());

        module(manager).downloadUpdate(JavaOnlyMap.of("downloadUrl", "http://localhost/"), false, promise.create());

        assertEquals("The update has no usable packageHash: null", promise.error.getMessage());
    }

    @Test
    public void anUnexpectedErrorInADownloadRejectsAndDoesNotBlockTheUpdate() {
        module(new FailingUpdateManager()).downloadUpdate(JavaOnlyMap.of("packageHash", "new"), false, promise.create());

        assertSame(unexpected, promise.error);
        assertFalse(settings.isFailedHash("new"));
    }

    @Test
    public void anUnexpectedErrorInAnInstallRejects() {
        module(new FailingUpdateManager()).installUpdate(JavaOnlyMap.of("packageHash", "new"),
                CodePushInstallMode.ON_NEXT_RESTART.getValue(), 0, promise.create());

        assertSame(unexpected, promise.error);
        assertFalse(settings.isPendingUpdate(null));
    }

    @Test
    public void anUnexpectedErrorInTheMetadataRejects() {
        module(new FailingUpdateManager()).getUpdateMetadata(CodePushUpdateState.LATEST.getValue(), promise.create());

        assertSame(unexpected, promise.error);
    }

    @Test
    public void anUnexpectedErrorInTheStatusReportRejects() {
        CodePush codePush = new CodePush("key", context) {
            @Override
            String getFirstRunHash() {
                return "new";
            }
        };

        module(codePush, new FailingUpdateManager()).getNewStatusReport(promise.create());

        assertSame(unexpected, promise.error);
    }

    @Test
    public void copyingAFolderThatCannotBeReadNamesTheFolder() {
        String missing = new File(files.getRoot(), "missing").getPath();

        IOException error = assertThrows(IOException.class,
                () -> FileUtils.copyDirectoryContents(missing, new File(files.getRoot(), "copy").getPath()));

        assertEquals("Unable to read the folder " + missing, error.getMessage());
    }

    @Test
    public void deletingAFolderThatCannotBeReadDoesNotThrow() {
        FileUtils.deleteFileOrFolderSilently(new File(files.getRoot(), "folder") {
            @Override
            public boolean isDirectory() {
                return true;
            }

            @Override
            public File[] listFiles() {
                return null;
            }
        });
    }

    private CodePushNativeModule module(CodePushUpdateManager manager) {
        return module(new CodePush("key", context), manager);
    }

    private CodePushNativeModule module(CodePush codePush, CodePushUpdateManager manager) {
        return new CodePushNativeModule(new FakeReactContext(context), codePush, manager,
                new CodePushTelemetryManager(context), settings);
    }

    private class FailingUpdateManager extends CodePushUpdateManager {
        FailingUpdateManager() {
            super(files.getRoot().getPath());
        }

        @Override
        public String downloadPackage(JSONObject updatePackage, String expectedBundleFileName,
                                    DownloadProgressCallback progressCallback, String stringPublicKey) {
            throw unexpected;
        }

        @Override
        public void installPackage(JSONObject updatePackage, boolean removePendingUpdate) {
            throw unexpected;
        }

        @Override
        public JSONObject getCurrentPackage() {
            throw unexpected;
        }

        @Override
        public JSONObject getPackage(String packageHash) {
            throw unexpected;
        }
    }
}
