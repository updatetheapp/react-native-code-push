package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.MessageDigest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

// The hash of a full update. Some servers and older versions of the CLI send another hash.
public class UpdateHashTest {
    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private ServerSocket server;
    private byte[] update;
    private CodePushUpdateManager manager;

    @Before
    public void startTheServer() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        manager = new CodePushUpdateManager(files.getRoot().getPath());
    }

    @After
    public void stopTheServer() throws IOException {
        server.close();
    }

    @Test
    public void anUpdateWithAnotherHashIsAcceptedByDefault() throws Exception {
        update = zip();
        download("other");
        assertEquals("other", manager.getPackage("other").getString("packageHash"));

        update = "bundle".getBytes();
        download("another");
        assertEquals("another", manager.getPackage("another").getString("packageHash"));
    }

    @Test
    public void theSettingRefusesAZipWithAnotherHash() throws Exception {
        manager.setVerifyUpdateHash(true);
        update = zip();

        assertThrows(CodePushInvalidUpdateException.class, () -> download("other"));
    }

    @Test
    public void theSettingRefusesASingleFileWithAnotherHash() {
        manager.setVerifyUpdateHash(true);
        update = "bundle".getBytes();

        assertThrows(CodePushInvalidUpdateException.class, () -> download("other"));
    }

    @Test
    public void theSettingAcceptsTheRightHash() throws Exception {
        manager.setVerifyUpdateHash(true);

        update = zip();
        String manifest = "[\"CodePush/index.android.bundle:" + sha256("bundle".getBytes()) + "\"]";
        download(sha256(manifest.getBytes()));

        update = "bundle".getBytes();
        download(sha256(update));
    }

    // The test classes of Android give no string back, so this only shows that the library looks for the setting.
    @Test
    public void theSettingIsAStringOfTheApp() {
        RunningApp app = new RunningApp(files.getRoot());
        app.stop();

        assertTrue(app.context.askedStrings.contains("CodePushVerifyUpdateHash"));
    }

    private void download(String hash) throws Exception {
        Thread answer = new Thread(() -> {
            try (Socket socket = server.accept()) {
                socket.getInputStream().read(new byte[4096]);
                socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Length: " + update.length + "\r\n\r\n").getBytes());
                socket.getOutputStream().write(update);
            } catch (IOException e) {
                // The test ended before the download.
            }
        });
        answer.setDaemon(true);
        answer.start();

        JSONObject updatePackage = new JSONObject()
                .put("packageHash", hash)
                .put("downloadUrl", "http://localhost:" + server.getLocalPort() + "/");
        manager.downloadPackage(updatePackage, "index.android.bundle", progress -> { }, null);
    }

    private static byte[] zip() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("CodePush/index.android.bundle"));
            zip.write("bundle".getBytes());
        }
        return bytes.toByteArray();
    }

    private static String sha256(byte[] content) throws Exception {
        return String.format("%064x", new java.math.BigInteger(1, MessageDigest.getInstance("SHA-256").digest(content)));
    }
}
