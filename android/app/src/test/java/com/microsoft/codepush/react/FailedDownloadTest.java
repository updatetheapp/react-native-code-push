package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.facebook.react.bridge.JavaOnlyMap;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

// Update "one" runs and "two" waits for the restart. Then the server offers "one" again.
public class FailedDownloadTest {
    private static final String BUNDLE = "index.android.bundle";

    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private ServerSocket server;
    private volatile byte[] answer;
    // Runs when the server has the request, before it answers.
    private volatile Runnable duringTheDownload = () -> { };
    private RunningApp app;

    // Not an exception, so that no code of the library handles it.
    private static class ProcessDied extends Error {
    }

    @Before
    public void installTwoUpdates() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread answers = new Thread(this::serve);
        answers.setDaemon(true);
        answers.start();

        app = new RunningApp(files.getRoot());
        installAndRestart("one");
        app.module.notifyApplicationReady(new FakePromise().create());
        app.download("two");
        app.install("two", CodePushInstallMode.ON_NEXT_RESTART, 0);
    }

    @After
    public void stopTheApp() throws IOException {
        app.stop();
        server.close();
    }

    @Test
    public void aServerErrorKeepsTheUpdateToGoBackTo() throws IOException {
        answer = "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes();

        assertNotNull(download("one").error);

        assertTheRollbackRuns("old one");
    }

    @Test
    public void aCutOffDownloadKeepsTheUpdateToGoBackTo() throws IOException {
        answer = "HTTP/1.1 200 OK\r\nContent-Length: 100\r\nConnection: close\r\n\r\nbundle".getBytes();

        assertNotNull(download("one").error);

        assertNoLeftovers();
        assertTheRollbackRuns("old one");
    }

    @Test
    public void aProcessThatEndsInTheDownloadKeepsTheUpdateToGoBackTo() throws IOException {
        answer = ok("new one".getBytes());

        assertThrows(ProcessDied.class, () -> app.manager.downloadPackage(update("one"), BUNDLE, progress -> {
            throw new ProcessDied();
        }, null));

        assertTheRollbackRuns("old one");
    }

    @Test
    public void aZipWithoutABundleKeepsTheUpdateToGoBackTo() throws IOException {
        answer = ok(zip("other.txt", "other"));

        assertTrue(download("one").error instanceof CodePushInvalidUpdateException);

        assertTheRollbackRuns("old one");
    }

    @Test
    public void anEmptyAnswerIsAFailedDownload() throws IOException {
        for (byte[] response : new byte[][]{ok(new byte[0]), okWithoutALength(new byte[0])}) {
            answer = response;

            assertNotNull(download("one").error);
            assertNotNull(download("three").error);

            assertFalse(app.settings.isFailedHash("three"));
            assertFalse(new File(files.getRoot(), "CodePush/three").exists());
            assertNoLeftovers();
        }
        assertTheRollbackRuns("old one");
    }

    // A fault of the release. The phone would find the empty file at each start and download the update again.
    @Test
    public void aZipWithAnEmptyBundleIsAFailedUpdate() throws IOException {
        answer = ok(zip(BUNDLE, "", "image.png", "image"));

        assertTrue(download("three").error instanceof CodePushInvalidUpdateException);

        assertEquals("not_a_package", app.settings.getFailedUpdate("three").optString("failedReason"));
        assertFalse(new File(files.getRoot(), "CodePush/three").exists());
        assertNoLeftovers();
        assertTheRollbackRuns("old one");
    }

    @Test
    public void aCompleteDownloadReplacesTheWholeFolder() throws IOException {
        for (byte[] body : new byte[][]{"new one".getBytes(), zip(BUNDLE, "new one")}) {
            app.write("CodePush/one/left-over.txt", "");
            answer = ok(body);

            assertNull(download("one").error);

            assertEquals("new one", read("one/" + BUNDLE));
            assertFalse(new File(files.getRoot(), "CodePush/one/left-over.txt").exists());
            assertNoLeftovers();
        }
        assertTheRollbackRuns("new one");
    }

    // The server builds this zip for the update that waits.
    @Test
    public void aDiffReplacesTheFolderToo() throws Exception {
        app.write("CodePush/two/image.png", "image");
        app.write("CodePush/two/deleted.png", "deleted");
        app.write("CodePush/one/left-over.txt", "");
        String hash = hashOf("new one", "image");
        assertTrue(new File(files.getRoot(), "CodePush/one").renameTo(new File(files.getRoot(), "CodePush/" + hash)));
        answer = ok(zip(BUNDLE, "new one", "hotcodepush.json", "{\"deletedFiles\":[\"deleted.png\"]}"));

        assertNull(download(hash).error);

        Map<String, String> expected = new TreeMap<>();
        expected.put(BUNDLE, "new one");
        expected.put("image.png", "image");
        Map<String, String> found = new TreeMap<>();
        for (File file : new File(files.getRoot(), "CodePush/" + hash).listFiles()) {
            if (!file.getName().equals("app.json")) {
                found.put(file.getName(), new String(Files.readAllBytes(file.toPath())));
            }
        }
        assertEquals(expected, found);
        assertEquals(hash, app.manager.getPackage(hash).optString("packageHash"));
        assertNoLeftovers();
    }

    // The server sends the files that changed since update "two". They do not fit to another version.
    @Test
    public void changedFilesAreNotBlockedWhenAnotherUpdateIsInstalledInBetween() throws Exception {
        assertChangedFilesAreNotBlocked(this::installUpdateThree);
    }

    @Test
    public void changedFilesAreNotBlockedAfterARollbackInBetween() throws Exception {
        assertChangedFilesAreNotBlocked(() -> app.manager.rollbackPackage("two"));
    }

    @Test
    public void changedFilesAreNotBlockedAfterClearUpdatesInBetween() throws Exception {
        assertChangedFilesAreNotBlocked(() -> app.codePush.clearUpdates());
    }

    // A rollback deletes the files first and then writes which update is the current one.
    @Test
    public void changedFilesAreNotBlockedInTheMiddleOfARollback() throws Exception {
        Thread downloading = Thread.currentThread();
        CountDownLatch areFilesDeleted = new CountDownLatch(1);
        Thread rollback = new Thread(() -> {
            synchronized (CodePushUpdateManager.sInstallLock) {
                FileUtils.deleteDirectoryAtPath(new File(files.getRoot(), "CodePush/two").getPath());
                areFilesDeleted.countDown();
                long end = System.currentTimeMillis() + 1000;
                while (downloading.getState() != Thread.State.BLOCKED && System.currentTimeMillis() < end) {
                    Thread.yield();
                }
                app.manager.rollbackPackage("two");
            }
        });

        assertChangedFilesAreNotBlocked(() -> {
            rollback.start();
            try {
                areFilesDeleted.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        rollback.join();
    }

    private void assertChangedFilesAreNotBlocked(Runnable change) throws Exception {
        app.write("CodePush/two/image.png", "image");
        String hash = hashOf("new", "image");
        answer = ok(zip(BUNDLE, "new", "hotcodepush.json", "{\"deletedFiles\":[]}"));
        duringTheDownload = change;

        Throwable error = download(hash).error;

        assertNotNull(error);
        assertFalse(error.toString(), error instanceof CodePushInvalidUpdateException);
        assertFalse(app.settings.isFailedHash(hash));
        assertFalse(new File(files.getRoot(), "CodePush/" + hash).exists());
        assertNoLeftovers();

        // The next check. The server knows the version that is installed now, and sends all files.
        duringTheDownload = () -> { };
        answer = ok(zip(BUNDLE, "new", "image.png", "image"));
        assertNull(download(hash).error);
        assertEquals("image", read(hash + "/image.png"));
    }

    @Test
    public void aFullUpdateInstallsAlsoWhenAnotherOneIsInstalledInBetween() throws Exception {
        String hash = hashOf("new", "image");
        answer = ok(zip(BUNDLE, "new", "image.png", "image"));
        duringTheDownload = this::installUpdateThree;

        assertNull(download(hash).error);

        assertEquals("three", app.manager.getCurrentPackageHash());
        assertEquals("image", read(hash + "/image.png"));
    }

    private void installUpdateThree() {
        try {
            app.download("three");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        app.install("three", CodePushInstallMode.ON_NEXT_RESTART, 0);
    }

    // A fault of the server or of the release. The same manifest would come again with each check.
    @Test
    public void aManifestWithAWrongTypeIsAFailedUpdate() throws IOException {
        int number = 0;
        for (String manifest : new String[]{"[]", "[{\"deletedFiles\":[]}]", "{\"deletedFiles\":{}}", "{\"deletedFiles\":\"image.png\"}",
                "{\"deletedFiles\":null}", "{\"deletedFiles\":[1]}", "{\"deletedFiles\":[null]}", "{\"deletedFiles\":[[]]}"}) {
            String hash = "wrong type " + number++;
            answer = ok(zip(BUNDLE, "new", "hotcodepush.json", manifest));

            Throwable error = download(hash).error;

            assertTrue(manifest + error, error instanceof CodePushInvalidUpdateException);
            assertEquals("not_a_package", app.settings.getFailedUpdate(hash).optString("failedReason"));
            assertFalse(new File(files.getRoot(), "CodePush/" + hash).exists());
            assertNoLeftovers();
        }
        assertTheRollbackRuns("old one");
    }

    @Test
    public void aManifestThatIsNoJsonIsNotAFailedUpdate() throws IOException {
        for (String manifest : new String[]{"", "{\"deletedFiles\":[\"image", "[", "<html></html>"}) {
            answer = ok(zip(BUNDLE, "new", "hotcodepush.json", manifest));

            Throwable error = download("three").error;

            assertNotNull(manifest, error);
            assertFalse(manifest + error, error instanceof CodePushInvalidUpdateException);
            assertFalse(app.settings.isFailedHash("three"));
            assertNoLeftovers();
        }
    }

    // iOS takes it too. The hash of a diff is always checked, so a file that should be gone is found.
    @Test
    public void aManifestWithoutDeletedFilesDeletesNothing() throws Exception {
        app.write("CodePush/two/image.png", "image");
        String hash = hashOf("new", "image");
        answer = ok(zip(BUNDLE, "new", "hotcodepush.json", "{}"));

        assertNull(download(hash).error);

        assertEquals("new", read(hash + "/" + BUNDLE));
        assertEquals("image", read(hash + "/image.png"));
    }

    @Test
    public void aFailedDownloadLeavesNothing() throws IOException {
        answer = ok(zip("other.txt", "other"));

        download("one");

        assertNoLeftovers();
    }

    @Test
    public void anUpdateWithAWrongHashLeavesNothing() throws IOException {
        app.manager.setVerifyUpdateHash(true);
        for (byte[] body : new byte[][]{"new".getBytes(), zip(BUNDLE, "new")}) {
            answer = ok(body);

            assertThrows(CodePushInvalidUpdateException.class,
                    () -> app.manager.downloadPackage(update("three"), BUNDLE, progress -> { }, null));

            assertEquals(Arrays.asList("codepush.json", "one", "two"),
                    Arrays.stream(new File(files.getRoot(), "CodePush").list()).sorted().collect(Collectors.toList()));
        }
    }

    @Test
    public void theNextStartRemovesWhatABrokenDownloadLeft() throws IOException {
        app.write("CodePush/download.zip", "half");
        app.write("CodePush/unzipped/CodePush/image.png", "half");
        // The last write is more than one hour ago.
        long before = System.currentTimeMillis() - 61 * 60 * 1000L;
        for (String path : new String[]{"CodePush/unzipped/CodePush/image.png", "CodePush/unzipped/CodePush", "CodePush/unzipped"}) {
            assertTrue(new File(app.files, path).setLastModified(before));
        }

        app.startAgain();

        assertNoLeftovers();
        assertEquals("two", app.manager.getCurrentPackageHash());
    }

    // React Native can build a new instance of the library in the same process.
    @Test
    public void aNewInstanceDoesNotStopARunningDownload() throws Exception {
        answer = ok("new one".getBytes());

        app.manager.downloadPackage(update("one"), BUNDLE, progress -> app.startAgain(), null);

        assertEquals("new one", read("one/" + BUNDLE));
    }

    // Android 14 and newer throw a ZipException for such a name, when they open the zip and when they read the entry.
    // Java on a computer does so for an entry that is marked as encrypted, in the same two places.
    @Test
    public void aFileNameThatAndroidRefusesIsAFailedUpdate() throws IOException {
        for (String name : new String[]{"../x", "/x", "CodePush/../x", "CodePush/.."}) {
            byte[] body = markAsEncrypted(zip(BUNDLE, "bundle", name, "x"), name);
            for (boolean hasLength : new boolean[]{true, false}) {
                String hash = "refused " + name.replace("/", "-") + hasLength;
                answer = hasLength ? ok(body) : okWithoutALength(body);

                Throwable error = download(hash).error;

                assertTrue(name + error, error instanceof CodePushInvalidUpdateException);
                assertTrue(app.settings.isFailedHash(hash));
                assertFalse(new File(files.getRoot(), "CodePush/" + hash).exists());
                assertNoLeftovers();
            }
        }
    }

    @Test
    public void aDamagedZipIsNotAFailedUpdate() throws IOException {
        byte[] whole = zip(BUNDLE, "bundle", "a..b/..c", "x");
        byte[] damaged = markAsEncrypted(whole.clone(), "a..b/..c");
        for (byte[] response : new byte[][]{ok(damaged), okWithoutALength(damaged),
                ok(Arrays.copyOf(whole, 60)), okWithoutALength(Arrays.copyOf(whole, whole.length - 30))}) {
            answer = response;

            assertNotNull(download("three").error);

            assertFalse(app.settings.isFailedHash("three"));
            assertNoLeftovers();
        }
        answer = ok(whole);
        assertNull(download("three").error);
    }

    private void installAndRestart(String hash) throws IOException {
        app.download(hash);
        app.write("CodePush/" + hash + "/" + BUNDLE, "old " + hash);
        app.install(hash, CodePushInstallMode.ON_NEXT_RESTART, 0);
        app.startAgain();
    }

    // Update "two" crashes in its first start.
    private void assertTheRollbackRuns(String bundle) throws IOException {
        app.startAgain();
        app.settings.setLoadingUpdateHadScreen();
        app.startAgain();

        assertTrue(app.settings.isFailedHash("two"));
        assertEquals(new File(files.getRoot(), "CodePush/one/" + BUNDLE).getAbsolutePath(),
                app.codePush.getJSBundleFileInternal(BUNDLE));
        assertEquals(bundle, read("one/" + BUNDLE));
    }

    private void assertNoLeftovers() {
        assertFalse(new File(files.getRoot(), "CodePush/download.zip").exists());
        assertFalse(new File(files.getRoot(), "CodePush/unzipped").exists());
    }

    private FakePromise download(String hash) {
        app.codePush.getJSBundleFileInternal(BUNDLE);
        FakePromise promise = new FakePromise();
        app.module.downloadUpdate(JavaOnlyMap.of("packageHash", hash, "appVersion", "1.0.0", "downloadUrl", url()), false, promise.create());
        return promise;
    }

    private JSONObject update(String hash) {
        return new JSONObject(Map.of("packageHash", hash, "downloadUrl", url()));
    }

    private String url() {
        return "http://localhost:" + server.getLocalPort() + "/";
    }

    private String read(String path) throws IOException {
        return new String(Files.readAllBytes(new File(files.getRoot(), "CodePush/" + path).toPath()));
    }

    // The hash as the CLI builds it.
    private static String hashOf(String bundle, String image) throws Exception {
        String manifest = "[\"image.png:" + sha256(image) + "\",\"" + BUNDLE + ":" + sha256(bundle) + "\"]";
        return sha256(manifest);
    }

    private static String sha256(String content) throws Exception {
        return String.format("%064x", new BigInteger(1, MessageDigest.getInstance("SHA-256").digest(content.getBytes())));
    }

    private static byte[] markAsEncrypted(byte[] zip, String name) {
        String bytes = new String(zip, StandardCharsets.ISO_8859_1);
        // Before the name are 30 bytes with the flags at 6, and in the directory at the end 46 bytes with the flags at 8.
        zip[bytes.indexOf(name) - 30 + 6] |= 1;
        zip[bytes.lastIndexOf(name) - 46 + 8] |= 1;
        return zip;
    }

    private static byte[] ok(byte[] body) throws IOException {
        return response("Content-Length: " + body.length + "\r\n", body);
    }

    private static byte[] okWithoutALength(byte[] body) throws IOException {
        return response("", body);
    }

    private static byte[] response(String header, byte[] body) throws IOException {
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        response.write(("HTTP/1.1 200 OK\r\n" + header + "Connection: close\r\n\r\n").getBytes());
        response.write(body);
        return response.toByteArray();
    }

    // The names and the contents of the files.
    private static byte[] zip(String... files) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (int i = 0; i < files.length; i += 2) {
                zip.putNextEntry(new ZipEntry(files[i]));
                zip.write(files[i + 1].getBytes());
            }
        }
        return bytes.toByteArray();
    }

    private void serve() {
        while (true) {
            try (Socket socket = server.accept()) {
                socket.getInputStream().read(new byte[4096]);
                duringTheDownload.run();
                socket.getOutputStream().write(answer);
            } catch (IOException e) {
                // The test ended.
                return;
            }
        }
    }
}
