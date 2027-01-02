package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
import java.util.Arrays;
import java.util.Collections;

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
    public void withoutPatchesNothingIsRead() {
        CodePushBundlePatch.BinaryBundle neverRead = () -> {
            throw new AssertionError("The bundle was read");
        };

        for (Object wrong : new Object[]{null, "text", 1, JSONObject.NULL, new JSONObject(), new JSONArray()}) {
            assertNull(CodePushBundlePatch.find(wrong, "new", codePush.getPath(), installed, neverRead));
        }
    }

    @Test
    public void thePatchForABundleOfThisPhoneIsFound() throws Exception {
        assertEquals("a", find(entry(1, "installed", "a")).url);
        assertEquals("b", find(entry(1, "other", "a"), entry(1, "binary", "b")).url);
        assertNothingToTry("no_match", find(entry(1, "other", "a")));
    }

    @Test
    public void anUnknownVersionOrAnIncompleteEntryIsSkipped() throws Exception {
        for (Object version : new Object[]{0, 2, 1.5, "1", true, JSONObject.NULL}) {
            assertNothingToTry("no_match", find(entry(version, "installed", "a")));
        }
        // The bridge of React Native has only this type of number.
        assertEquals("a", find(entry(1.0, "installed", "a")).url);
        assertEquals("b", find("text", JSONObject.NULL, new JSONObject(), new JSONObject().put("version", 1),
                new JSONObject().put("version", 1).put("baseHash", hash("installed")), entry(1, "installed", "").put("url", 1),
                entry(1, "installed", "b")).url);
    }

    @Test
    public void aBundleThatCannotBeReadMeansTheFullUpdate() throws Exception {
        for (Throwable problem : new Throwable[]{new IOException(), new IllegalStateException(), new OutOfMemoryError(), new StackOverflowError()}) {
            assertNothingToTry("failed", findInApp(throwing(problem), entry(1, "binary", "a")));
        }
        assertNothingToTry("no_match", findInApp(null, entry(1, "binary", "a")));
        assertNothingToTry("no_match", CodePushBundlePatch.find(new JSONArray().put(entry(1, "installed", "a")), "new",
                codePush.getPath(), new File("/missing"), null));
    }

    @Test
    public void thePatchOfTheInstalledBundleGivesTheFolderOfTheFullUpdate() throws Exception {
        unzip("installed-2", patchThatAppends(9, "-2"));

        start(entry(1, "installed", "a")).apply(unzipped, working, BUNDLE);

        assertOnlyTheBundle("installed-2");
        assertEquals("installed", read(installed));
    }

    @Test
    public void thePatchOfTheBundleInTheAppGivesTheFolderOfTheFullUpdate() throws Exception {
        unzip("binary-2", patchThatAppends(6, "-2"));

        start(entry(1, "binary", "a")).apply(unzipped, working, BUNDLE);

        assertOnlyTheBundle("binary-2");
    }

    @Test
    public void anotherResultIsRefused() throws Exception {
        unzip("something else", patchThatAppends(9, "-2"));
        changeManifest("size", 11);

        assertRefused("another hash", "hash_wrong");

        assertFalse(new File(unzipped, "CodePush/" + BUNDLE).exists());
    }

    @Test
    public void aBaseThatChangedAfterTheCheckIsRefused() throws Exception {
        unzip("installed-2", patchThatAppends(9, "-2"));
        CodePushBundlePatch patch = start(entry(1, "installed", "a"));
        write(installed, "INSTALLED");

        assertEquals("hash_wrong", resultOfFailedApply(patch));
    }

    @Test
    public void aWrongManifestIsRefused() throws Exception {
        Object[][] changes = {{"version", 2}, {"version", null}, {"version", "1"}, {"version", 1.5}, {"version", true},
                {"size", null}, {"size", 10}, {"size", "11"}, {"size", 11.5}, {"size", -11}, {"size", 1e30},
                {"bundle", null}, {"bundle", "CodePush/libapp.so"}, {"bundle", "../" + BUNDLE}, {"bundle", 1},
                {"patch", null}, {"patch", "../../../installed/" + BUNDLE}, {"patch", "CodePush/missing"}};
        for (Object[] change : changes) {
            unzip("installed-2", patchThatAppends(9, "-2"));
            changeManifest((String) change[0], change[1]);

            assertRefused(change[0] + "=" + change[1], "patch_refused");
        }
        write(new File(unzipped, CodePushBundlePatch.MANIFEST_FILE_NAME), "{\"version\":1");
        assertRefused("cut off", "patch_refused");
        assertTrue(new File(unzipped, CodePushBundlePatch.MANIFEST_FILE_NAME).delete());
        assertRefused("no manifest", "patch_refused");
    }

    // Each of these has all the right fields.
    @Test
    public void aManifestWithMoreThanAFewLevelsIsRefused() throws Exception {
        for (int levels : new int[]{20, 5_000, 30_000}) {
            unzip("installed-2", patchThatAppends(9, "-2"));
            File manifest = new File(unzipped, CodePushBundlePatch.MANIFEST_FILE_NAME);
            String lists = String.join("", Collections.nCopies(levels, "[")) + String.join("", Collections.nCopies(levels, "]"));
            write(manifest, read(manifest).replaceFirst("\\{", "{\"more\":" + lists + ","));

            assertRefused(levels + " levels", "patch_refused");
        }
    }

    @Test
    public void anUpdateWithABundleAndAPatchIsRefused() throws Exception {
        unzip("installed-2", patchThatAppends(9, "-2"));
        write(new File(unzipped, "CodePush/" + BUNDLE), "installed-2");

        assertRefused("two bundles", "patch_refused");
    }

    @Test
    public void aManifestWithoutItsHashIsRefused() throws Exception {
        for (Object hash : new Object[]{null, "", 1}) {
            unzip("installed-2", patchThatAppends(9, "-2"));
            changeManifest("hash", hash);

            assertRefused("hash=" + hash, "hash_wrong");
        }
    }

    // The process can end at any moment from the request on.
    @Test
    public void theTryIsRecordedWhenItStarts() throws Exception {
        CodePushBundlePatch patch = find(entry(1, "installed", "a"));
        assertFalse(record().exists());

        patch.startTry(60_000);

        assertNothingToTry("interrupted", findAgain("new"));
        assertEquals("Another update", "a", findAgain("next").url);
    }

    @Test
    public void afterAFailureTheNextDownloadKnowsTheResult() throws Exception {
        unzip("installed-2", "damaged".getBytes());
        CodePushBundlePatch patch = start(entry(1, "installed", "a"));

        assertEquals("patch_refused", resultOfFailedApply(patch));

        assertNothingToTry("patch_refused", findAgain("new"));
        assertEquals("Another update", "a", findAgain("next").url);
    }

    @Test
    public void afterASuccessNoRecordStays() throws Exception {
        unzip("installed-2", patchThatAppends(9, "-2"));
        CodePushBundlePatch patch = start(entry(1, "installed", "a"));
        patch.apply(unzipped, working, BUNDLE);

        patch.succeeded();

        assertEquals("applied", patch.getResult());
        assertFalse(record().exists());
    }

    // Two downloads can run at the same time. Without its record a broken patch would be tried again.
    @Test
    public void aSuccessKeepsTheRecordOfAnotherUpdate() throws Exception {
        CodePushBundlePatch patch = start(entry(1, "installed", "a"));
        findAgain("next").startTry(60_000);

        patch.succeeded();

        assertEquals("applied", patch.getResult());
        assertNothingToTry("interrupted", findAgain("next"));
    }

    @Test
    public void theResultSaysWhereAnExceptionCameFrom() throws Exception {
        IOException problem = new IOException();
        CodePushBundlePatch patch = find(entry(1, "installed", "a"));
        patch.failed(problem);
        assertEquals("before the request", "failed", patch.getResult());

        patch = start(entry(1, "installed", "a"));
        patch.failed(problem);
        assertEquals("during the download", "download_failed", patch.getResult());

        unzip("installed-2", patchThatAppends(9, "-2"));
        patch = start(entry(1, "installed", "a"));
        patch.apply(unzipped, working, BUNDLE);
        patch.failed(problem);
        assertEquals("in the checks of the update", "update_failed", patch.getResult());
    }

    @Test
    public void everyProblemOfTheBundleInTheAppIsAnIOException() throws Exception {
        for (Throwable problem : new Throwable[]{new IOException(), new IllegalStateException(), new CodePushInvalidUpdateException(""),
                new OutOfMemoryError(), new StackOverflowError()}) {
            unzip("binary-2", patchThatAppends(6, "-2"));
            record().delete();
            boolean[] wasFound = new boolean[1];
            CodePushBundlePatch patch = findInApp(() -> {
                if (wasFound[0]) {
                    return throwing(problem).open();
                }
                wasFound[0] = true;
                return binary.open();
            }, entry(1, "binary", "a"));
            patch.startTry(60_000);

            assertEquals("failed", resultOfFailedApply(patch));
        }
    }

    @Test
    public void aTryEndsWithItsTime() throws Exception {
        unzip("installed-2", patchThatAppends(9, "-2"));
        CodePushBundlePatch patch = find(entry(1, "installed", "a"));
        patch.startTry(60_000);
        patch.checkTime();
        patch.startTry(0);

        assertThrows(CodePushBundlePatch.PatchException.class, patch::checkTime);
        assertEquals("too_slow", resultOfFailedApply(patch));
    }

    @Test
    public void withoutARecordNothingIsTried() throws Exception {
        CodePushBundlePatch patch = find(entry(1, "installed", "a"));
        // A folder in the place of the new file makes the write fail, like a disk without free space.
        assertTrue(new File(codePush, CodePushBundlePatch.TRIED_FILE_NAME + ".new/x").mkdirs());

        IOException problem = assertThrows(IOException.class, () -> patch.startTry(60_000));
        patch.failed(problem);

        assertEquals("failed", patch.getResult());
    }

    private void assertRefused(String name, String result) throws Exception {
        CodePushBundlePatch patch = start(entry(1, "installed", "a"));
        boolean hadBundle = new File(unzipped, "CodePush/" + BUNDLE).exists();

        assertEquals(name, result, resultOfFailedApply(patch));

        assertEquals(name, "installed", read(installed));
        assertEquals(name, hadBundle, new File(unzipped, "CodePush/" + BUNDLE).exists());
    }

    private String resultOfFailedApply(CodePushBundlePatch patch) {
        patch.failed(assertThrows(IOException.class, () -> patch.apply(unzipped, working, BUNDLE)));
        return patch.getResult();
    }

    private static void assertNothingToTry(String result, CodePushBundlePatch patch) {
        assertNull(patch.url);
        assertEquals(result, patch.getResult());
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

    private File record() {
        return new File(codePush, CodePushBundlePatch.TRIED_FILE_NAME);
    }

    // Starts without a record of an earlier try.
    private CodePushBundlePatch find(Object... patches) {
        record().delete();
        return CodePushBundlePatch.find(new JSONArray(Arrays.asList(patches)), "new", codePush.getPath(), installed, binary);
    }

    private CodePushBundlePatch start(Object... patches) throws IOException {
        CodePushBundlePatch patch = find(patches);
        patch.startTry(60_000);
        return patch;
    }

    private CodePushBundlePatch findAgain(String updateHash) throws JSONException {
        return CodePushBundlePatch.find(new JSONArray().put(entry(1, "installed", "a")), updateHash, codePush.getPath(), installed, binary);
    }

    private CodePushBundlePatch findInApp(CodePushBundlePatch.BinaryBundle bundle, JSONObject patch) {
        return CodePushBundlePatch.find(new JSONArray().put(patch), "new", codePush.getPath(), null, bundle);
    }

    private static CodePushBundlePatch.BinaryBundle throwing(Throwable problem) {
        return () -> {
            if (problem instanceof IOException) throw (IOException) problem;
            if (problem instanceof Error) throw (Error) problem;
            throw (RuntimeException) problem;
        };
    }

    private static JSONObject entry(Object version, String base, String url) throws JSONException {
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
