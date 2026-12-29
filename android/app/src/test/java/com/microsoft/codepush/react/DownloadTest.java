package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;

import org.json.JSONException;
import org.json.JSONObject;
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
import java.net.SocketTimeoutException;
import java.nio.file.Files;

// Downloads from a server on this computer that sends exactly the given bytes.
public class DownloadTest {
    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private ServerSocket server;
    // A field, because the garbage collector closes a socket that nobody uses.
    private Socket socket;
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

    @Test(timeout = 3000)
    public void aServerThatNeverAnswersEndsTheDownload() {
        // The system accepts the connection, and nobody answers.
        manager.mDownloadTimeoutMillis = 200;

        assertThrows(SocketTimeoutException.class, this::download);
    }

    @Test(timeout = 3000)
    public void aServerThatStopsInTheMiddleEndsTheDownload() {
        manager.mDownloadTimeoutMillis = 200;
        answer("HTTP/1.1 200 OK\r\nContent-Length: 6\r\n\r\nbun", false);

        assertThrows(SocketTimeoutException.class, this::download);
    }

    @Test
    public void aDownloadWithoutALengthIsAccepted() throws Exception {
        answer("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n6\r\nbundle\r\n0\r\n\r\n", true);

        download();

        File bundle = new File(manager.getPackageFolderPath("new"), "index.android.bundle");
        assertEquals("bundle", new String(Files.readAllBytes(bundle.toPath())));
    }

    @Test
    public void aCutOffDownloadWithoutALengthIsRejected() {
        answer("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n6\r\nbun", true);

        assertThrows(IOException.class, this::download);
        assertFalse(new File(manager.getPackageFolderPath("new")).exists());
    }

    private void download() throws IOException, JSONException {
        JSONObject update = new JSONObject()
                .put("packageHash", "new")
                .put("downloadUrl", "http://localhost:" + server.getLocalPort() + "/");
        manager.downloadPackage(update, "index.android.bundle", progress -> { }, null);
    }

    private void answer(String response, boolean close) {
        Thread thread = new Thread(() -> {
            try {
                socket = server.accept();
                socket.getInputStream().read(new byte[4096]);
                socket.getOutputStream().write(response.getBytes());
                socket.getOutputStream().flush();
                if (close) {
                    socket.close();
                }
            } catch (IOException e) {
                // The test ended before the download.
            }
        });
        thread.setDaemon(true);
        thread.start();
    }
}
