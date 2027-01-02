package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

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

    // Without a length only the directory at the end of a zip shows that nothing is missing. One file in this
    // zip is a zip too, so a download that ends there also ends with a directory.
    @Test
    public void aZipWithoutALengthIsAcceptedOnlyWhenItIsWhole() throws Exception {
        byte[] whole = zip("CodePush/index.android.bundle", "bundle".getBytes(),
                "CodePush/a.zip", zip("inner.txt", "inner".getBytes()),
                "CodePush/image.png", "image".getBytes());

        for (int length = 0; length < whole.length; length++) {
            answerWithoutALength(Arrays.copyOf(whole, length));
            assertThrows("cut after " + length, IOException.class, this::download);
        }

        answerWithoutALength(whole);
        download();
        assertEquals("image", new String(Files.readAllBytes(
                new File(manager.getPackageFolderPath("new"), "CodePush/image.png").toPath())));
    }

    // HttpURLConnection does not follow a redirect from http to https or back, and gives the page of the redirect.
    @Test
    public void aRedirectThatIsNotFollowedIsNotAnUpdate() {
        answer("HTTP/1.1 302 Found\r\nLocation: https://localhost:1/\r\nContent-Length: 6\r\n\r\nbundle", true);

        assertThrows(IOException.class, this::download);
        assertFalse(new File(manager.getPackageFolderPath("new")).exists());
    }

    @Test
    public void anAnswerWithoutTheWholeFileIsNotAnUpdate() {
        answer("HTTP/1.1 206 Partial Content\r\nContent-Length: 6\r\n\r\nbundle", true);

        assertThrows(IOException.class, this::download);
    }

    @Test
    public void aWebPageIsNotAnUpdate() {
        for (String page : new String[]{"<html>Login</html>", "\r\n\t <!DOCTYPE html>", "\uFEFF<html>", "\uFEFF \n<html>"}) {
            answerWithoutALength(page.getBytes(StandardCharsets.UTF_8));

            assertThrows(page, IOException.class, this::download);
            assertFalse(page, new File(manager.getPackageFolderPath("new")).exists());
        }
    }

    // With a public key everything that is not a zip is refused, and a refused update is blocked.
    @Test
    public void aWebPageDoesNotBlockASignedUpdate() throws Exception {
        answerWithoutALength("<html>Login</html>".getBytes(StandardCharsets.UTF_8));

        assertThrows(IOException.class, this::downloadSigned);
    }

    @Test
    public void anEmptyAnswerDoesNotBlockASignedUpdate() {
        answer("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n", true);

        assertThrows(IOException.class, this::downloadSigned);
    }

    private void downloadSigned() throws Exception {
        JSONObject update = new JSONObject().put("packageHash", String.join("", Collections.nCopies(64, "a")))
                .put("downloadUrl", "http://localhost:" + server.getLocalPort() + "/");
        manager.downloadPackage(update, "index.android.bundle", progress -> { }, "key");
    }

    // Some file stores put an access token into the address, and apps send such errors to their error service.
    @Test
    public void anErrorDoesNotHaveTheParametersOfTheAddress() {
        String address = "http://localhost:" + server.getLocalPort() + "/path/file.zip";
        for (String response : new String[]{"404 Not Found\r\nContent-Length: 0\r\n\r\n", "503 Busy\r\nContent-Length: 0\r\n\r\n",
                "206 Partial Content\r\nContent-Length: 6\r\n\r\nbundle", "200 OK\r\nContent-Length: 6\r\n\r\n<html>"}) {
            answer("HTTP/1.1 " + response, true);

            Exception error = assertThrows(IOException.class, () -> download(address + "?token=secret#secret"));

            assertTrue(error.toString(), error.getMessage().contains(address));
            assertFalse(error.toString(), error.getMessage().contains("secret"));
        }
        Exception error = assertThrows(CodePushMalformedDataException.class, () -> download("unknown://host/file?token=secret"));
        assertFalse(error.toString(), error.getMessage().contains("secret"));
    }

    @Test
    public void aBundleThatStartsWithWhiteSpaceIsAnUpdate() throws Exception {
        answerWithoutALength("\uFEFF \n var a = 1 < 2".getBytes(StandardCharsets.UTF_8));

        download();

        assertTrue(new File(manager.getPackageFolderPath("new"), "index.android.bundle").exists());
    }

    @Test
    public void aServerThatDoesNotAcceptTheConnectionHasALimitToo() throws Exception {
        List<Integer> limits = new ArrayList<>();
        // The only way to a connection without a network. An unknown protocol, so no other test sees it.
        URL.setURLStreamHandlerFactory(protocol -> !protocol.equals("fake") ? null : new URLStreamHandler() {
            @Override
            protected URLConnection openConnection(URL url) {
                return new HttpURLConnection(url) {
                    @Override
                    public InputStream getInputStream() throws IOException {
                        limits.add(getConnectTimeout());
                        throw new IOException("no connection");
                    }

                    @Override
                    public void connect() {
                    }

                    @Override
                    public void disconnect() {
                    }

                    @Override
                    public boolean usingProxy() {
                        return false;
                    }
                };
            }
        });

        assertThrows(IOException.class, () -> download("fake://server/"));

        assertEquals(Collections.singletonList(60000), limits);
    }

    // The names and the contents of the files.
    private static byte[] zip(Object... files) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (int i = 0; i < files.length; i += 2) {
                // Stored without compression, so that the inner zip is in the outer one as it is.
                byte[] content = (byte[]) files[i + 1];
                CRC32 crc = new CRC32();
                crc.update(content);
                ZipEntry entry = new ZipEntry((String) files[i]);
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(content.length);
                entry.setCrc(crc.getValue());
                zip.putNextEntry(entry);
                zip.write(content);
            }
        }
        return bytes.toByteArray();
    }

    private void download() throws IOException, JSONException {
        download("http://localhost:" + server.getLocalPort() + "/");
    }

    private void download(String url) throws IOException, JSONException {
        JSONObject update = new JSONObject()
                .put("packageHash", "new")
                .put("downloadUrl", url);
        manager.downloadPackage(update, "index.android.bundle", progress -> { }, null);
    }

    private void answerWithoutALength(byte[] body) {
        byte[] head = "HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n".getBytes();
        byte[] response = Arrays.copyOf(head, head.length + body.length);
        System.arraycopy(body, 0, response, head.length, body.length);
        answer(response, true);
    }

    private void answer(String response, boolean close) {
        answer(response.getBytes(), close);
    }

    private void answer(byte[] response, boolean close) {
        Thread thread = new Thread(() -> {
            try {
                socket = server.accept();
                socket.getInputStream().read(new byte[4096]);
                socket.getOutputStream().write(response);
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
