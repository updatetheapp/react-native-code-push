package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.security.MessageDigest;

public class CodePushBundlePatchTest {
    private static final String BUNDLE = "index.android.bundle";

    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private final CodePushBundlePatch.BinaryBundle binary = () -> new ByteArrayInputStream("binary".getBytes());
    private File codePush;
    private File installed;
    private File unzipped;
    private File working;

    @Before
    public void createFolders() throws IOException {
        codePush = files.newFolder("CodePush");
        installed = new File(files.newFolder("CodePush", "installed"), BUNDLE);
        write(installed, "installed");
        working = files.newFolder("CodePush", "unzipped", "1");
        unzipped = files.newFolder("CodePush", "unzipped", "1", "content");
    }

    @Test
    public void withoutPatchesNothingIsRead() throws Exception {
        CodePushBundlePatch.BinaryBundle neverRead = () -> {
            throw new AssertionError("The bundle was read");
        };

        assertNull(CodePushBundlePatch.find(new JSONObject(), codePush.getPath(), installed, neverRead));
        for (Object wrong : new Object[]{"text", 1, JSONObject.NULL, new JSONObject(), new JSONArray()}) {
            JSONObject update = new JSONObject().put("packageHash", "new").put("bundlePatches", wrong);
            assertNull(CodePushBundlePatch.find(update, codePush.getPath(), installed, neverRead));
        }
    }

    @Test
    public void thePatchForABundleOfThisPhoneIsFound() throws Exception {
        assertEquals("a", find(entry(1, "installed", "a")).url);
        assertEquals("b", find(entry(1, "other", "a"), entry(1, "binary", "b")).url);
        assertNull(find(entry(1, "other", "a")));
    }

    @Test
    public void anUnknownVersionOrAnIncompleteEntryIsSkipped() throws Exception {
        assertNull(find(entry(2, "installed", "a")));
        assertNull(find(entry(0, "installed", "a")));
        assertEquals("b", find(entry(2, "installed", "a"), entry(1, "installed", "b")).url);
        assertEquals("b", find("text", JSONObject.NULL, new JSONObject(), new JSONObject().put("version", 1),
                new JSONObject().put("version", 1).put("baseHash", hash("installed")), entry(1, "installed", "b")).url);
    }

    @Test
    public void aBundleThatCannotBeReadMeansTheFullUpdate() throws Exception {
        CodePushBundlePatch.BinaryBundle missing = () -> {
            throw new IOException("There is no bundle in this app");
        };

        assertNull(CodePushBundlePatch.find(update(entry(1, "binary", "a")), codePush.getPath(), null, missing));
        assertNull(CodePushBundlePatch.find(update(entry(1, "binary", "a")), codePush.getPath(), null, null));
        assertNull(CodePushBundlePatch.find(update(entry(1, "installed", "a")), codePush.getPath(), new File("/missing"), missing));
    }

    @Test
    public void thePatchOfTheInstalledBundleGivesTheFolderOfTheFullUpdate() throws Exception {
        unzip("installed-2", patchThatAppends(9, "-2"));

        find(entry(1, "installed", "a")).apply(unzipped, working, BUNDLE);

        assertOnlyTheBundle("installed-2");
        assertEquals("installed", read(installed));
    }

    @Test
    public void thePatchOfTheBundleInTheAppGivesTheFolderOfTheFullUpdate() throws Exception {
        unzip("binary-2", patchThatAppends(6, "-2"));

        find(entry(1, "binary", "a")).apply(unzipped, working, BUNDLE);

        assertOnlyTheBundle("binary-2");
    }

    @Test
    public void anotherResultIsRefused() throws Exception {
        unzip("something else", patchThatAppends(9, "-2"));
        changeManifest("size", 11);
        CodePushBundlePatch patch = find(entry(1, "installed", "a"));

        assertThrows(IOException.class, () -> patch.apply(unzipped, working, BUNDLE));

        assertFalse(new File(unzipped, "CodePush/" + BUNDLE).exists());
    }

    @Test
    public void aBaseThatChangedAfterTheCheckIsRefused() throws Exception {
        unzip("installed-2", patchThatAppends(9, "-2"));
        CodePushBundlePatch patch = find(entry(1, "installed", "a"));
        write(installed, "INSTALLED");

        assertThrows(IOException.class, () -> patch.apply(unzipped, working, BUNDLE));
    }

    @Test
    public void aWrongManifestIsRefused() throws Exception {
        Object[][] changes = {{"version", 2}, {"version", null}, {"size", null}, {"size", 10}, {"hash", null},
                {"bundle", null}, {"bundle", "CodePush/libapp.so"}, {"bundle", "../" + BUNDLE}, {"bundle", 1},
                {"patch", null}, {"patch", "../../../installed/" + BUNDLE}, {"patch", "CodePush/missing"}};
        for (Object[] change : changes) {
            unzip("installed-2", patchThatAppends(9, "-2"));
            changeManifest((String) change[0], change[1]);

            assertRefused(change[0] + "=" + change[1]);
        }
        write(new File(unzipped, CodePushBundlePatch.MANIFEST_FILE_NAME), "{\"version\":1");
        assertRefused("cut off");
        assertTrue(new File(unzipped, CodePushBundlePatch.MANIFEST_FILE_NAME).delete());
        assertRefused("no manifest");
    }

    @Test
    public void anUpdateWithABundleAndAPatchIsRefused() throws Exception {
        unzip("installed-2", patchThatAppends(9, "-2"));
        write(new File(unzipped, "CodePush/" + BUNDLE), "installed-2");

        assertRefused("two bundles");
    }

    @Test
    public void thePatchOfAnUpdateIsTriedOnce() throws Exception {
        unzip("installed-2", "damaged".getBytes());
        assertRefused("damaged");

        assertNull("The same update", CodePushBundlePatch.find(update(entry(1, "installed", "a")), codePush.getPath(), installed, binary));
        JSONObject next = update(entry(1, "installed", "a")).put("packageHash", "next");
        assertNotNull("Another update", CodePushBundlePatch.find(next, codePush.getPath(), installed, binary));
    }

    // The process can end at any moment of the work, so the record must be there before it starts.
    @Test
    public void theTryIsRecordedBeforeTheWork() throws Exception {
        unzip("binary-2", patchThatAppends(6, "-2"));
        File record = new File(codePush, CodePushBundlePatch.TRIED_FILE_NAME);
        boolean[] wasRecorded = new boolean[1];
        CodePushBundlePatch.BinaryBundle binary = () -> {
            wasRecorded[0] = record.exists();
            return this.binary.open();
        };
        CodePushBundlePatch patch = CodePushBundlePatch.find(update(entry(1, "binary", "a")), codePush.getPath(), null, binary);
        assertFalse(record.exists());

        patch.apply(unzipped, working, BUNDLE);

        assertTrue(wasRecorded[0]);
    }

    @Test
    public void withoutARecordNothingIsTried() throws Exception {
        unzip("installed-2", patchThatAppends(9, "-2"));
        // A folder in the place of the new file makes the write fail, like a disk without free space.
        assertTrue(new File(codePush, CodePushBundlePatch.TRIED_FILE_NAME + ".new/x").mkdirs());

        assertRefused("no record");
        assertFalse(new File(working, "patched.bundle").exists());
    }

    private void assertRefused(String name) throws JSONException {
        CodePushBundlePatch patch = find(entry(1, "installed", "a"));
        assertThrows(name, IOException.class, () -> patch.apply(unzipped, working, BUNDLE));
        assertEquals(name, "installed", read(installed));
    }

    private void assertOnlyTheBundle(String content) {
        assertEquals(content, read(new File(unzipped, "CodePush/" + BUNDLE)));
        assertEquals(1, unzipped.list().length);
        assertEquals(1, new File(unzipped, "CodePush").list().length);
    }

    // What the zip of the server has in it.
    private void unzip(String newBundle, byte[] patch) throws Exception {
        File folder = new File(unzipped, "CodePush");
        folder.mkdirs();
        Files.write(new File(folder, BUNDLE + ".patch").toPath(), patch);
        write(new File(unzipped, CodePushBundlePatch.MANIFEST_FILE_NAME), new JSONObject()
                .put("version", 1)
                .put("bundle", "CodePush/" + BUNDLE)
                .put("patch", "CodePush/" + BUNDLE + ".patch")
                .put("hash", hash(newBundle))
                .put("size", newBundle.length()).toString());
    }

    private void changeManifest(String key, Object value) throws Exception {
        File file = new File(unzipped, CodePushBundlePatch.MANIFEST_FILE_NAME);
        write(file, new JSONObject(read(file)).put(key, value).toString());
    }

    private static byte[] patchThatAppends(int oldSize, String text) throws IOException {
        return new TestPatch(oldSize + text.length()).step(oldSize, text, 0).gzip();
    }

    // Each test starts without a record of an earlier try.
    private CodePushBundlePatch find(Object... patches) throws JSONException {
        new File(codePush, CodePushBundlePatch.TRIED_FILE_NAME).delete();
        return CodePushBundlePatch.find(update(patches), codePush.getPath(), installed, binary);
    }

    private static JSONObject update(Object... patches) throws JSONException {
        return new JSONObject().put("packageHash", "new").put("bundlePatches", new JSONArray(patches));
    }

    private static JSONObject entry(int version, String base, String url) throws JSONException {
        return new JSONObject().put("version", version).put("baseHash", hash(base)).put("url", url);
    }

    private static String hash(String text) {
        try {
            return String.format("%064x", new BigInteger(1, MessageDigest.getInstance("SHA-256").digest(text.getBytes())));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static void write(File file, String text) throws IOException {
        Files.write(file.toPath(), text.getBytes());
    }

    private static String read(File file) {
        try {
            return new String(Files.readAllBytes(file.toPath()));
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }
}
