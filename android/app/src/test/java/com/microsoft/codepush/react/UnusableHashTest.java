package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.facebook.react.bridge.JavaOnlyMap;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

// One update runs and another one waits for the restart. An update without a usable hash must change neither of them.
public class UnusableHashTest {
    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private final AtomicInteger requests = new AtomicInteger();
    private ServerSocket server;
    private RunningApp app;

    @Before
    public void installTwoUpdates() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread answers = new Thread(this::answer);
        answers.setDaemon(true);
        answers.start();

        app = new RunningApp(files.getRoot());
        app.write("other", "of the app");
        app.download("running");
        app.write("CodePush/running/index.android.bundle", "running");
        app.install("running", CodePushInstallMode.ON_NEXT_RESTART, 0);
        app.startAgain();
        assertRuns("running");
        app.module.notifyApplicationReady(new FakePromise().create());
        app.download("waiting");
        app.write("CodePush/waiting/index.android.bundle", "waiting");
        app.install("waiting", CodePushInstallMode.ON_NEXT_RESTART, 0);
    }

    @After
    public void stopTheApp() throws IOException {
        app.stop();
        server.close();
    }

    @Test
    public void nullIsRefused() throws IOException {
        assertIsRefused(update("packageHash", null));
    }

    @Test
    public void aMissingHashIsRefused() throws IOException {
        assertIsRefused(update());
    }

    @Test
    public void anEmptyHashIsRefused() throws IOException {
        assertIsRefused(update("packageHash", ""));
    }

    @Test
    public void aNumberIsRefused() throws IOException {
        assertIsRefused(update("packageHash", 1.0));
    }

    @Test
    public void theFolderItselfIsRefused() throws IOException {
        assertIsRefused(update("packageHash", "."));
    }

    @Test
    public void theFolderAboveIsRefused() throws IOException {
        assertIsRefused(update("packageHash", ".."));
    }

    @Test
    public void aPathOutsideTheFolderIsRefused() throws IOException {
        assertIsRefused(update("packageHash", "../other"));
    }

    @Test
    public void aPathInsideTheRunningUpdateIsRefused() throws IOException {
        assertIsRefused(update("packageHash", "running/index.android.bundle"));
    }

    @Test
    public void aSlashAndACombiningCharacterAreRefused() throws IOException {
        assertIsRefused(update("packageHash", "a/\u0338b"));
    }

    // No file can have a name with it.
    @Test
    public void aNulCharacterIsRefused() throws IOException {
        assertIsRefused(update("packageHash", "a\0b"));
    }

    @Test
    public void theNameOfTheStatusFileIsRefused() throws IOException {
        assertIsRefused(update("packageHash", "codepush.json"));
    }

    // The status file is written under this name first.
    @Test
    public void theNameOfTheNewStatusFileIsRefused() throws IOException {
        assertIsRefused(update("packageHash", "codepush.json.new"));
    }

    @Test
    public void theNameOfTheDownloadIsRefused() throws IOException {
        assertIsRefused(update("packageHash", "download.zip"));
    }

    @Test
    public void theNameOfTheUnzippedFolderIsRefused() throws IOException {
        assertIsRefused(update("packageHash", "unzipped"));
    }

    // The record of a tried patch has this name, and it is written under the second name first.
    @Test
    public void theNameOfTheTriedPatchIsRefused() throws IOException {
        assertIsRefused(update("packageHash", "bundle-patch-tried"));
        assertIsRefused(update("packageHash", "bundle-patch-tried.new"));
    }

    // Other servers can use another format than the CLI.
    @Test
    public void aHashInAnotherFormatIsAccepted() {
        for (String hash : new String[]{"v1.2-beta", "sha256:Ab+c=", "..new", "with space"}) {
            FakePromise promise = download(update("packageHash", hash));

            assertNull(hash, promise.error);
            assertTrue(hash, new File(files.getRoot(), "CodePush/" + hash + "/index.android.bundle").exists());
        }
    }

    private void assertIsRefused(JavaOnlyMap update) throws IOException {
        Map<String, String> filesBefore = filesOfTheApp();
        String pendingBefore = app.settings.getPendingUpdate().toString();

        for (boolean verifyUpdateHash : new boolean[]{false, true}) {
            app.manager.setVerifyUpdateHash(verifyUpdateHash);
            FakePromise promise = download(update);

            assertEquals(filesBefore, filesOfTheApp());
            assertEquals(0, requests.get());
            assertTrue("No useful error: " + promise.error, String.valueOf(promise.error).contains("packageHash"));
            assertEquals(pendingBefore, app.settings.getPendingUpdate().toString());
            assertNull(app.context.getSharedPreferences(null, 0).getString("CODE_PUSH_FAILED_UPDATES", null));
        }

        app.startAgain();
        assertRuns("waiting");
    }

    private void assertRuns(String hash) {
        assertEquals(new File(files.getRoot(), "CodePush/" + hash + "/index.android.bundle").getAbsolutePath(),
                app.codePush.getJSBundleFileInternal("index.android.bundle"));
    }

    private FakePromise download(JavaOnlyMap update) {
        FakePromise promise = new FakePromise();
        app.module.downloadUpdate(update, false, promise.create());
        return promise;
    }

    private JavaOnlyMap update(Object... hash) {
        JavaOnlyMap update = JavaOnlyMap.of(hash);
        update.putString("downloadUrl", "http://localhost:" + server.getLocalPort() + "/");
        return update;
    }

    private Map<String, String> filesOfTheApp() throws IOException {
        Map<String, String> found = new TreeMap<>();
        Path root = files.getRoot().toPath();
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : (Iterable<Path>) paths::iterator) {
                found.put(root.relativize(path).toString(), Files.isDirectory(path) ? "folder" : new String(Files.readAllBytes(path)));
            }
        }
        return found;
    }

    private void answer() {
        while (true) {
            try (Socket socket = server.accept()) {
                requests.incrementAndGet();
                socket.getInputStream().read(new byte[4096]);
                socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 6\r\nConnection: close\r\n\r\nbundle".getBytes());
            } catch (IOException e) {
                // The test ended.
                return;
            }
        }
    }
}
