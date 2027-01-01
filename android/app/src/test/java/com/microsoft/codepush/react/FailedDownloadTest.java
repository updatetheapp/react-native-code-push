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
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

// Update "one" runs and "two" waits for the restart. Then the server offers "one" again.
public class FailedDownloadTest {
    private static final String BUNDLE = "index.android.bundle";

    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private ServerSocket server;
    private volatile byte[] answer;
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

    @Test
    public void aFailedDownloadLeavesNothing() throws IOException {
        answer = ok(zip("other.txt", "other"));

        download("one");

        assertNoLeftovers();
    }

    @Test
    public void theNextStartRemovesWhatABrokenDownloadLeft() throws IOException {
        app.write("CodePush/download.zip", "half");
        app.write("CodePush/unzipped/CodePush/image.png", "half");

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

    private static byte[] ok(byte[] body) throws IOException {
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        response.write(("HTTP/1.1 200 OK\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n").getBytes());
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
                socket.getOutputStream().write(answer);
            } catch (IOException e) {
                // The test ended.
                return;
            }
        }
    }
}
