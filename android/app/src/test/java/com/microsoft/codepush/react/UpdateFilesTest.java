package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

public class UpdateFilesTest {
    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private CodePushUpdateManager manager;

    @Before
    public void installRunningAndPendingUpdate() throws IOException {
        write("codepush.json", "{\"previousPackage\":\"running\",\"currentPackage\":\"pending\"}");
        write("running/app.json", "{\"packageHash\":\"running\"}");
        write("pending/app.json", "{\"packageHash\":\"pending\"}");
        manager = new CodePushUpdateManager(files.getRoot().getPath());
    }

    @Test
    public void aFailedWriteKeepsTheInstalledUpdates() throws JSONException {
        // A folder in the place of the new file makes the write fail, like a disk without free space.
        assertTrue(new File(files.getRoot(), "CodePush/codepush.json.new/x").mkdirs());

        assertThrows(CodePushUnknownException.class, () -> manager.installPackage(update("next"), true));

        assertEquals("pending", manager.getCurrentPackage().getString("packageHash"));
        assertEquals("running", manager.getPreviousPackage().getString("packageHash"));
    }

    @Test
    public void installReplacesThePendingUpdate() throws JSONException {
        manager.installPackage(update("next"), true);

        assertEquals("next", manager.getCurrentPackageHash());
        assertEquals("running", manager.getPreviousPackage().getString("packageHash"));
        assertEquals(false, new File(files.getRoot(), "CodePush/pending").exists());
    }

    @Test
    public void aCutOffFileRejectsTheInstall() throws IOException {
        write("codepush.json", "{\"currentPack");

        assertThrows(CodePushUnknownException.class, () -> manager.installPackage(update("next"), false));
    }

    private JSONObject update(String hash) throws JSONException {
        return new JSONObject().put("packageHash", hash);
    }

    private void write(String path, String content) throws IOException {
        File file = new File(files.getRoot(), "CodePush/" + path);
        file.getParentFile().mkdirs();
        Files.write(file.toPath(), content.getBytes());
    }
}
