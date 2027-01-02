package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.facebook.react.bridge.JavaOnlyArray;
import com.facebook.react.bridge.JavaOnlyMap;
import com.facebook.react.bridge.ReadableMap;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

// The whole way of a patch through downloadUpdate. The update "new" replaces the installed one.
public class BundlePatchDownloadTest {
    private static final String NAME = "index.android.bundle";
    private static final String BUNDLE = "CodePush/" + NAME;
    private static final String IMAGE = "CodePush/logo.png";
    private static final String PATCH = "CodePush/main.patch";
    private static final String MANIFEST = "codepush-bundle-patch.json";

    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private final List<String> requests = Collections.synchronizedList(new ArrayList<>());
    private ServerSocket server;
    private volatile byte[] patchAnswer;
    private volatile byte[] fullAnswer;
    // Between two bytes of the patch.
    private volatile int pauseMillis = 0;
    private final AtomicInteger slowBytes = new AtomicInteger();
    private volatile int fullDelayMillis = 0;
    // Runs when the server has the first request, before it answers.
    private volatile Runnable duringTheDownload = null;
    private RunningApp app;
    private Map<String, String> content;
    private String hash;
    private String installed;

    // Not an exception, so that no code of the library handles it.
    private static class ProcessDied extends Error {
    }

    @BeforeClass
    public static void createKeys() throws Exception {
        SignatureCheckTest.createKeys();
    }

    @Before
    public void installAnUpdate() throws Exception {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread answers = new Thread(this::serve);
        answers.setDaemon(true);
        answers.start();
        app = new RunningApp(files.getRoot());
        app.bundleName = NAME;
        startFresh(false);
    }

    @After
    public void stopTheApp() throws IOException {
        app.stop();
        server.close();
    }

    // One installed update, no record, and a server that has the new update in full and as a good patch.
    private void startFresh(boolean isSigned) throws Exception {
        FileUtils.deleteFileOrFolderSilently(codePush());
        Map<String, String> old = new TreeMap<>();
        old.put(BUNDLE, "installed");
        old.put("CodePush/old.png", "old");
        installed = SignatureCheckTest.hashOf(old);
        for (Map.Entry<String, String> file : old.entrySet()) {
            app.write("CodePush/" + installed + "/" + file.getKey(), file.getValue());
        }
        app.write("CodePush/" + installed + "/app.json", new JSONObject().put("packageHash", installed).put("bundlePath", BUNDLE).toString());
        app.write("CodePush/codepush.json", new JSONObject().put("currentPackage", installed).toString());

        content = new TreeMap<>();
        content.put(BUNDLE, "installed-2");
        content.put(IMAGE, "image");
        hash = SignatureCheckTest.hashOf(content);
        app.publicKey = isSigned ? SignatureCheckTest.publicKey() : null;
        if (isSigned) {
            content = SignatureCheckTest.sign(content, hash, SignatureCheckTest.ours);
        }
        fullAnswer = ok(zip(bytes(content)));
        patchAnswer = ok(patchZip(content));
        pauseMillis = 0;
        duringTheDownload = null;
        requests.clear();
    }

    @Test
    public void thePatchGivesTheUpdate() throws Exception {
        for (boolean isSigned : new boolean[]{false, true}) {
            startFresh(isSigned);

            assertEquals("applied", resultOf(download(patches("installed"))));

            assertRequests("/patch");
            assertTheUpdateIsComplete();
            assertNull(record());
        }
    }

    @Test
    public void theFirstUpdateOfANewInstallComesAsAPatchToo() throws Exception {
        FileUtils.deleteFileOrFolderSilently(codePush());
        content.put(BUNDLE, "binary-2");
        hash = SignatureCheckTest.hashOf(content);
        patchAnswer = ok(patchZip(content));

        assertEquals("applied", resultOf(download(patches("binary"))));

        assertRequests("/patch");
        assertTheUpdateIsComplete();
    }

    // The server has the files that changed since the installed update.
    @Test
    public void aDiffCanHaveAPatchToo() throws Exception {
        content.put("CodePush/old.png", "old");
        content.put(IMAGE, "image");
        hash = SignatureCheckTest.hashOf(content);
        Map<String, byte[]> diff = patchFiles(content);
        diff.remove("CodePush/old.png");
        // The old bundle is in the copy of the installed update, so the patched one replaces it.
        diff.put("hotcodepush.json", "{\"deletedFiles\":[]}".getBytes());
        patchAnswer = ok(zip(diff));

        assertEquals("applied", resultOf(download(patches("installed"))));

        assertRequests("/patch");
        assertTheUpdateIsComplete();
    }

    // The same as before there were patches: the same files, requests and fields.
    @Test
    public void withoutAListNothingIsNew() throws Exception {
        ReadableMap answer = download(null);

        assertFalse(answer.hasKey("bundlePatchResult"));
        assertRequests("/full");
        assertTheUpdateIsComplete();
        assertNull(record());
        assertEquals(0, app.binaryBundleReads);
    }

    @Test
    public void withoutAListTheInstalledUpdateIsNotRead() throws Exception {
        app.manager = new CodePushUpdateManager(files.getRoot().getPath()) {
            @Override
            public String getCurrentPackageBundlePath(String bundleFileName) {
                throw new AssertionError("The path was read");
            }
        };
        app.createModule();

        download(null);

        assertTheUpdateIsComplete();
    }

    @Test
    public void aPatchForAnotherBundleIsNotLoaded() throws Exception {
        assertEquals("no_match", resultOf(download(patches("other"))));

        assertRequests("/full");
        assertTheUpdateIsComplete();
        assertNull(record());
    }

    // The path of the installed bundle is only needed for a patch, so a damaged file may not stop the full update.
    @Test
    public void aDamagedStatusFileDoesNotStopTheFullUpdate() throws Exception {
        app.write("CodePush/codepush.json", "{");

        assertEquals("no_match", resultOf(download(patches("installed"))));

        assertRequests("/full");
        assertTheUpdateIsComplete();
    }

    @Test
    public void everyFailureEndsInTheFullUpdateAndIsNotRepeated() throws Exception {
        for (boolean isSigned : new boolean[]{false, true}) {
            startFresh(isSigned);
            Map<String, byte[]> damaged = patchFiles(content);
            damaged.get(PATCH)[12] ^= 0x55;
            Map<String, byte[]> withoutManifest = patchFiles(content);
            withoutManifest.remove(MANIFEST);
            Map<String, byte[]> otherFiles = patchFiles(content);
            otherFiles.put("CodePush/more.txt", "more".getBytes());
            byte[] whole = patchZip(content);

            Map<String, byte[]> answers = new TreeMap<>();
            answers.put("patch_refused, damaged", ok(zip(damaged)));
            answers.put("patch_refused, no manifest", ok(zip(withoutManifest)));
            // The hash check is strict, although CodePushVerifyUpdateHash is off.
            answers.put("update_failed, other files", ok(zip(otherFiles)));
            answers.put("download_failed, 404", "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes());
            answers.put("download_failed, no zip", ok("installed-2".getBytes()));
            answers.put("download_failed, web page", ok("<html>".getBytes()));
            answers.put("download_failed, empty", ok(new byte[0]));
            answers.put("download_failed, cut off", Arrays.copyOf(ok(whole), ok(whole).length - 20));
            answers.put("download_failed, damaged zip", ok(Arrays.copyOf(whole, 60)));
            for (Map.Entry<String, byte[]> answer : answers.entrySet()) {
                startFresh(isSigned);
                patchAnswer = answer.getValue();
                assertTheFullUpdateFollows(answer.getKey(), answer.getKey().split(",")[0]);
            }
        }
    }

    @Test
    public void aPatchWithoutAValidSignatureEndsInTheFullUpdate() throws Exception {
        for (KeyPair key : new KeyPair[]{null, SignatureCheckTest.foreign}) {
            startFresh(true);
            Map<String, String> unsigned = new TreeMap<>(content);
            unsigned.remove("CodePush/.codepushrelease");
            patchAnswer = ok(patchZip(key == null ? unsigned : SignatureCheckTest.sign(unsigned, hash, key)));

            assertTheFullUpdateFollows(key == null ? "no signature" : "foreign key", "update_failed");
        }
    }

    @Test
    public void aServerThatNeverEndsThePatchCostsOnlyTheLimit() throws Exception {
        app.manager.mMaxPatchMillis = 300;
        pauseMillis = 20;

        assertTheFullUpdateFollows("slow", "too_slow");

        // The limit counts during the download, not only after it.
        assertTrue(slowBytes + " of " + patchAnswer.length, slowBytes.get() < patchAnswer.length);
    }

    // The limit for one read starts again with each byte.
    @Test
    public void headersThatNeverEndCostOnlyTheLimit() throws Exception {
        app.manager.mMaxPatchMillis = 300;
        pauseMillis = 20;
        patchAnswer = ("HTTP/1.1 200 OK\r\nX-Long: " + new String(new char[500]).replace('\0', 'x') + "\r\n\r\n").getBytes();

        assertTheFullUpdateFollows("slow headers", "too_slow");

        assertTrue(slowBytes + " bytes", slowBytes.get() < 200);
    }

    // Otherwise each patch leaves a thread that runs until the process ends.
    @Test
    public void theTimerOfTheLimitEndsWithTheTry() throws Exception {
        for (boolean isGood : new boolean[]{true, false}) {
            startFresh(false);
            patchAnswer = isGood ? patchAnswer : ok("no zip".getBytes());
            download(patches("installed"));

            long end = System.currentTimeMillis() + 5000;
            while (isTimerRunning() && System.currentTimeMillis() < end) {
                Thread.sleep(5);
            }
            assertFalse(isTimerRunning());
        }
    }

    private static boolean isTimerRunning() {
        return Thread.getAllStackTraces().keySet().stream().anyMatch(thread -> thread.getName().equals("CodePushPatchLimit"));
    }

    // Only for the patch. The full update keeps its minute.
    @Test
    public void anAddressThatDoesNotAnswerCostsOneTry() throws Exception {
        app.manager.mPatchTimeoutMillis = 200;
        fullDelayMillis = 500;
        patchAnswer = null;

        assertTheFullUpdateFollows("no answer", "download_failed");
    }

    // The same as on iOS.
    @Test
    public void theLimitsOfAPatch() {
        assertEquals(15 * 1000, app.manager.mPatchTimeoutMillis);
        assertEquals(2 * 60 * 1000, app.manager.mMaxPatchMillis);
        assertEquals(60 * 1000, app.manager.mDownloadTimeoutMillis);
    }

    private enum Try { NO_LIST, PATCH_BREAKS, PATCH_IS_GOOD }

    @Test
    public void anotherUpdateIsInstalledDuringTheTry() throws Exception {
        assertABaseThatChangesBlocksNothing("install", this::installAnotherUpdate);
    }

    @Test
    public void aRollbackDuringTheTry() throws Exception {
        assertABaseThatChangesBlocksNothing("rollback", () -> app.manager.rollbackPackage(installed));
    }

    private void assertABaseThatChangesBlocksNothing(String name, Runnable change) throws Exception {
        for (Try next : new Try[]{Try.NO_LIST, Try.PATCH_BREAKS}) {
            String row = name + ", " + next;
            assertOrdinaryError(row, downloadDuring(change, next, true));
            assertRequests(next == Try.NO_LIST ? new String[]{"/full"} : new String[]{"/patch", "/full"});
            assertNothingUnfinishedIsLeft(row);

            // All files of the update are there, so the installed one does not matter.
            assertNull(row, downloadDuring(change, next, false).error);
            assertTrue(row, new File(codePush(), hash).exists());
            assertNothingUnfinishedIsLeft(row);
        }
    }

    // The full update would have the changed files for the old version too.
    @Test
    public void aPatchThatFindsAnotherInstalledVersionEndsTheDownload() throws Exception {
        assertOrdinaryError("install", downloadDuring(this::installAnotherUpdate, Try.PATCH_IS_GOOD, true));

        assertRequests("/patch");
        assertNothingUnfinishedIsLeft("install");
        // The next download of this update takes the full one.
        assertEquals(hash + "\nupdate_failed", record());
    }

    @Test
    public void clearUpdatesEndsTheWholeDownload() throws Exception {
        for (boolean isDiff : new boolean[]{true, false}) {
            for (Try next : Try.values()) {
                String row = "clear, " + next + ", diff " + isDiff;
                assertOrdinaryError(row, downloadDuring(() -> app.codePush.clearUpdates(), next, isDiff));
                assertRequests(next == Try.NO_LIST ? "/full" : "/patch");
                assertNothingIsLeft(row);
            }
        }
    }

    // The markers go first. A download that fails right then must not take the full update.
    @Test
    public void theFirstStepOfClearUpdatesEndsTheDownloadToo() throws Exception {
        for (Try next : new Try[]{Try.PATCH_BREAKS, Try.PATCH_IS_GOOD}) {
            assertOrdinaryError(next.name(), downloadDuring(() -> {
                for (File workingFolder : new File(codePush(), "unzipped").listFiles()) {
                    assertTrue(new File(workingFolder, "in-use").delete());
                }
            }, next, false));
            assertRequests("/patch");
            assertNothingUnfinishedIsLeft(next.name());
        }
    }

    @Test
    public void clearUpdatesWhileAPatchIsLookedForEndsTheDownload() throws Exception {
        for (String base : new String[]{"binary", "other"}) {
            startFresh(false);
            app.manager.setBinaryBundle(() -> {
                app.codePush.clearUpdates();
                return new ByteArrayInputStream("binary".getBytes());
            });
            FakePromise promise = new FakePromise();
            app.module.downloadUpdate(update(patches(base)), false, promise.create());

            assertOrdinaryError(base, promise);
            assertRequests();
            assertNothingIsLeft(base);
        }
    }

    private FakePromise downloadDuring(Runnable change, Try next, boolean isDiff) throws Exception {
        startFresh(false);
        if (isDiff) {
            content.put("CodePush/old.png", "old");
            hash = SignatureCheckTest.hashOf(content);
            Map<String, byte[]> full = bytes(content);
            Map<String, byte[]> patch = patchFiles(content);
            for (Map<String, byte[]> diff : Arrays.asList(full, patch)) {
                diff.remove("CodePush/old.png");
                diff.put("hotcodepush.json", "{\"deletedFiles\":[]}".getBytes());
            }
            fullAnswer = ok(zip(full));
            patchAnswer = ok(zip(patch));
        }
        if (next == Try.PATCH_BREAKS) {
            patchAnswer = Arrays.copyOf(patchAnswer, patchAnswer.length - 20);
        }
        duringTheDownload = change;
        FakePromise promise = new FakePromise();
        app.module.downloadUpdate(update(next == Try.NO_LIST ? null : patches("installed")), false, promise.create());
        return promise;
    }

    private void installAnotherUpdate() {
        try {
            app.download("three");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        app.install("three", CodePushInstallMode.ON_NEXT_RESTART, 0);
    }

    private void assertOrdinaryError(String row, FakePromise promise) {
        assertNotNull(row, promise.error);
        assertFalse(row + ": " + promise.error, promise.error instanceof CodePushInvalidUpdateException);
        assertFalse(row, app.settings.isFailedHash(hash));
        assertFalse(row, new File(codePush(), hash).exists());
    }

    private void assertNothingUnfinishedIsLeft(String row) {
        assertFalse(row, new File(codePush(), "unzipped").exists());
    }

    private void assertNothingIsLeft(String row) {
        String[] left = codePush().list();
        assertTrue(row + ": " + Arrays.toString(left), left == null || left.length == 0);
    }

    @Test
    public void aPatchThatRunsOutOfMemoryEndsInTheFullUpdate() throws Exception {
        boolean[] hasFailed = {false};
        // Without a length the first event comes during the download.
        patchAnswer = new String(patchAnswer, "ISO-8859-1").replaceFirst("Content-Length: \\d+\r\n", "").getBytes("ISO-8859-1");

        String result = app.manager.downloadPackage(CodePushUtils.convertReadableToJsonObject(update(patches("installed"))), NAME, progress -> {
            if (!hasFailed[0]) {
                hasFailed[0] = true;
                throw new StackOverflowError();
            }
        }, null);

        assertTrue(hasFailed[0]);
        assertEquals("download_failed", result);
        assertRequests("/patch", "/full");
        assertEquals("installed-2", new String(Files.readAllBytes(new File(codePush(), hash + "/" + BUNDLE).toPath())));
        assertNoLeftovers();
    }

    @Test
    public void aDownloadThatRunsOutOfMemoryLeavesNothing() throws Exception {
        for (boolean hasList : new boolean[]{false, true}) {
            startFresh(false);
            assertThrows(StackOverflowError.class, () -> app.manager.downloadPackage(
                    CodePushUtils.convertReadableToJsonObject(update(hasList ? patches("other") : null)), NAME, progress -> {
                        throw new StackOverflowError();
                    }, null));

            assertFalse(new File(codePush(), hash).exists());
            assertNoLeftovers();
        }
    }

    // What JavaScript gets. The same as on iOS.
    @Test
    public void theProgressStartsAgainOnceAfterAFailedPatch() throws Exception {
        byte[] noise = new byte[900_000];
        new Random(1).nextBytes(noise);
        for (boolean isPatchLarger : new boolean[]{true, false}) {
            startFresh(false);
            Map<String, byte[]> full = bytes(content);
            Map<String, byte[]> patch = patchFiles(content);
            // Makes the hash of the patch wrong. The full update is accepted, because its check is not strict here.
            patch.put("CodePush/noise", isPatchLarger ? noise : Arrays.copyOf(noise, 300_000));
            full.put("CodePush/noise", isPatchLarger ? new byte[0] : noise);
            byte[] fullZip = zip(full);
            patchAnswer = ok(zip(patch));
            fullAnswer = ok(fullZip);
            List<long[]> events = new ArrayList<>();
            DownloadProgressEventDispatcher dispatcher = new DownloadProgressEventDispatcher(progress ->
                    events.add(new long[]{(long) progress.createWritableMap().getInt("totalBytes"), progress.getReceivedBytes()}));

            app.manager.downloadPackage(CodePushUtils.convertReadableToJsonObject(update(patches("installed"))), NAME, dispatcher::dispatch, null);

            assertRequests("/patch", "/full");
            int starts = 1;
            int completed = 0;
            long[] last = events.get(0);
            for (long[] event : events.subList(1, events.size())) {
                boolean isNewTotal = event[0] != last[0];
                assertTrue(isNewTotal || event[1] > last[1]);
                starts += isNewTotal ? 1 : 0;
                completed += event[0] == event[1] ? 1 : 0;
                last = event;
            }
            assertEquals(2, starts);
            assertEquals(1, completed);
            assertEquals(fullZip.length, last[0]);
            assertEquals(fullZip.length, last[1]);
        }
    }

    @Test
    public void afterAProcessThatEndedInTheTryTheFullUpdateIsLoaded() throws Exception {
        JSONObject update = CodePushUtils.convertReadableToJsonObject(update(patches("installed")));
        assertThrows(ProcessDied.class, () -> app.manager.downloadPackage(update, NAME, progress -> {
            throw new ProcessDied();
        }, null));
        app.startAgain();
        // A later start removes it, because another process could still use it.
        FileUtils.deleteFileOrFolderSilently(new File(codePush(), "unzipped"));
        requests.clear();

        assertEquals("interrupted", resultOf(download(patches("installed"))));

        assertRequests("/full");
        assertTheUpdateIsComplete();
    }

    @Test
    public void withoutARecordThePatchIsNotLoaded() throws Exception {
        // A folder in the place of the new file makes the write fail, like a disk without free space.
        assertTrue(new File(codePush(), "bundle-patch-tried.new/x").mkdirs());

        assertEquals("failed", resultOf(download(patches("installed"))));

        assertRequests("/full");
    }

    @Test
    public void whenBothDownloadsFailTheNextOneStillKnowsTheResult() throws Exception {
        patchAnswer = ok("no zip".getBytes());
        byte[] full = fullAnswer;
        fullAnswer = "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes();

        FakePromise failed = new FakePromise();
        app.module.downloadUpdate(update(patches("installed")), false, failed.create());

        assertNotNull(failed.error);
        assertRequests("/patch", "/full");
        assertFalse(app.settings.isFailedHash(hash));
        assertNoLeftovers();
        fullAnswer = full;
        assertEquals("download_failed", resultOf(download(patches("installed"))));
        assertTheUpdateIsComplete();
    }

    // The patch was good, but its folder could not be put in place. The full update is a bundle without a zip.
    @Test
    public void theFullUpdateDoesNotGetTheBundlePathOfThePatch() throws Exception {
        fullAnswer = ok("plain".getBytes());
        app.manager = new CodePushUpdateManager(files.getRoot().getPath()) {
            private boolean hasFailed = false;

            @Override
            public String getPackageFolderPath(String packageHash) {
                if (packageHash.equals(hash) && !hasFailed) {
                    hasFailed = true;
                    throw new IllegalStateException();
                }
                return super.getPackageFolderPath(packageHash);
            }
        };
        app.createModule();

        ReadableMap answer = download(patches("installed"));

        assertEquals("update_failed", resultOf(answer));
        assertFalse(answer.hasKey("bundlePath"));
        assertEquals("plain", new String(Files.readAllBytes(new File(codePush(), hash + "/" + NAME).toPath())));
    }

    // The full update is refused too, so this one is blocked and reported.
    @Test
    public void theListIsNotSavedWithARefusedUpdate() throws Exception {
        fullAnswer = ok(zip(Collections.singletonMap("other.txt", "other".getBytes())));
        patchAnswer = fullAnswer;

        FakePromise refused = new FakePromise();
        app.module.downloadUpdate(update(patches("installed")), false, refused.create());

        assertTrue(refused.error instanceof CodePushInvalidUpdateException);
        for (String key : new String[]{"CODE_PUSH_FAILED_UPDATES", "CODE_PUSH_UNREPORTED_ROLLBACKS"}) {
            String saved = app.context.getSharedPreferences(null, 0).getString(key, null);
            assertEquals(key, hash, new JSONArray(saved).getJSONObject(0).getString("packageHash"));
            assertFalse(saved, saved.contains("undlePatch"));
        }
    }

    // An app can take the completed event for the end of the download.
    @Test
    public void theCompletedEventComesOnlyWhenThePatchWasUsed() throws Exception {
        for (boolean isGood : new boolean[]{true, false}) {
            startFresh(false);
            if (!isGood) {
                patchAnswer = ok(zip(Collections.singletonMap("other.txt", "other".getBytes())));
            }
            List<String> completed = new ArrayList<>();
            app.manager.downloadPackage(CodePushUtils.convertReadableToJsonObject(update(patches("installed"))), NAME, progress -> {
                if (progress.isCompleted()) {
                    completed.add(String.join(" ", requests) + ", ready: " + new File(codePush(), hash).exists());
                }
            }, null);

            assertEquals(Collections.singletonList(isGood ? "/patch, ready: true" : "/patch /full, ready: false"), completed);
        }
    }

    @Test
    public void javaScriptLearnsTheVersionOfThePatches() {
        assertEquals(1, app.module.getConstants().get("codePushBundlePatchVersion"));
    }

    private void assertTheFullUpdateFollows(String name, String result) throws Exception {
        assertEquals(name, result, resultOf(download(patches("installed"))));

        assertRequests("/patch", "/full");
        assertTheUpdateIsComplete();
        assertFalse(name, app.settings.isFailedHash(hash));
        assertEquals(hash + "\n" + result, record());

        // For example after the user removed the updates, or when the install did not happen.
        FileUtils.deleteFileOrFolderSilently(new File(codePush(), hash));
        requests.clear();
        assertEquals(name, result, resultOf(download(patches("installed"))));
        assertRequests("/full");
        assertTheUpdateIsComplete();
    }

    private void assertTheUpdateIsComplete() throws Exception {
        Map<String, String> found = new TreeMap<>();
        File folder = new File(codePush(), hash);
        addFiles(folder, "", found);
        JSONObject metadata = new JSONObject(found.remove("app.json"));
        assertEquals(content, found);
        Map<String, Object> fields = new TreeMap<>();
        for (Iterator<String> keys = metadata.keys(); keys.hasNext(); ) {
            String key = keys.next();
            fields.put(key, metadata.get(key));
        }
        assertEquals(new TreeMap<>(Map.of("packageHash", hash, "downloadUrl", url("/full"), "binaryModifiedTime", "1",
                "bundlePath", "/" + BUNDLE)), fields);
        assertNoLeftovers();
    }

    private void assertNoLeftovers() {
        List<String> expected = Arrays.asList(installed, hash, "codepush.json", "bundle-patch-tried");
        for (String name : codePush().list()) {
            assertTrue("Left: " + name, expected.contains(name));
        }
    }

    private void assertRequests(String... paths) {
        assertEquals(Arrays.asList(paths), requests);
    }

    private static void addFiles(File folder, String path, Map<String, String> found) throws IOException {
        for (File file : folder.listFiles()) {
            if (file.isDirectory()) {
                addFiles(file, path + file.getName() + "/", found);
            } else {
                found.put(path + file.getName(), new String(Files.readAllBytes(file.toPath())));
            }
        }
    }

    private File codePush() {
        return new File(files.getRoot(), "CodePush");
    }

    private String record() throws IOException {
        File file = new File(codePush(), "bundle-patch-tried");
        return file.exists() ? new String(Files.readAllBytes(file.toPath())) : null;
    }

    private static String resultOf(ReadableMap answer) {
        return answer.hasKey("bundlePatchResult") ? answer.getString("bundlePatchResult") : null;
    }

    private ReadableMap download(JavaOnlyArray patches) {
        FakePromise promise = new FakePromise();
        app.module.downloadUpdate(update(patches), false, promise.create());
        assertNull(String.valueOf(promise.error), promise.error);
        return (ReadableMap) promise.value;
    }

    // What JavaScript hands over.
    private JavaOnlyMap update(JavaOnlyArray patches) {
        JavaOnlyMap update = JavaOnlyMap.of("packageHash", hash, "downloadUrl", url("/full"));
        if (patches != null) {
            update.putArray("bundlePatches", patches);
        }
        return update;
    }

    private JavaOnlyArray patches(String base) {
        return JavaOnlyArray.of(JavaOnlyMap.of("version", 1.0, "baseHash", sha256(base.getBytes()), "url", url("/patch")));
    }

    private String url(String path) {
        return "http://localhost:" + server.getLocalPort() + path;
    }

    private static byte[] patchZip(Map<String, String> content) throws Exception {
        return zip(patchFiles(content));
    }

    // The bundle is the old one with two more characters.
    private static Map<String, byte[]> patchFiles(Map<String, String> content) throws Exception {
        String bundle = content.get(BUNDLE);
        int oldSize = bundle.length() - 2;
        Map<String, byte[]> files = bytes(content);
        files.remove(BUNDLE);
        files.put(PATCH, new TestPatch(bundle.length()).step(oldSize, bundle.substring(oldSize), 0).gzip());
        files.put(MANIFEST, new JSONObject().put("version", 1).put("bundle", BUNDLE).put("patch", PATCH)
                .put("hash", sha256(bundle.getBytes())).put("size", bundle.length()).toString().getBytes());
        return files;
    }

    private static Map<String, byte[]> bytes(Map<String, String> content) {
        Map<String, byte[]> bytes = new TreeMap<>();
        for (Map.Entry<String, String> file : content.entrySet()) {
            bytes.put(file.getKey(), file.getValue().getBytes());
        }
        return bytes;
    }

    private static byte[] zip(Map<String, byte[]> files) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, byte[]> file : files.entrySet()) {
                zip.putNextEntry(new ZipEntry(file.getKey()));
                zip.write(file.getValue());
            }
        }
        return bytes.toByteArray();
    }

    private static String sha256(byte[] bytes) {
        try {
            return String.format("%064x", new BigInteger(1, MessageDigest.getInstance("SHA-256").digest(bytes)));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static byte[] ok(byte[] body) throws IOException {
        ByteArrayOutputStream answer = new ByteArrayOutputStream();
        answer.write(("HTTP/1.1 200 OK\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n").getBytes());
        answer.write(body);
        return answer.toByteArray();
    }

    private void serve() {
        while (true) {
            try {
                Socket socket = server.accept();
                new Thread(() -> answer(socket)).start();
            } catch (IOException e) {
                // The test ended.
                return;
            }
        }
    }

    private void answer(Socket socket) {
        try (Socket open = socket) {
            byte[] request = new byte[4096];
            int length = open.getInputStream().read(request);
            String path = new String(request, 0, length).split(" ")[1];
            requests.add(path);
            Runnable change = duringTheDownload;
            if (change != null) {
                duringTheDownload = null;
                change.run();
            }
            if (path.equals("/full")) {
                Thread.sleep(fullDelayMillis);
            }
            byte[] answer = path.equals("/patch") ? patchAnswer : fullAnswer;
            if (answer == null) {
                // Until the phone closes the connection.
                open.getInputStream().read();
                return;
            }
            OutputStream out = open.getOutputStream();
            if (path.equals("/full") || pauseMillis == 0) {
                out.write(answer);
                return;
            }
            for (byte next : answer) {
                slowBytes.incrementAndGet();
                out.write(next);
                out.flush();
                Thread.sleep(pauseMillis);
            }
        } catch (IOException | InterruptedException e) {
            // The phone closed the connection.
        }
    }
}
