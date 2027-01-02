package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.facebook.react.bridge.JavaOnlyArray;
import com.facebook.react.bridge.ReadableArray;
import com.facebook.react.bridge.ReadableMap;
import com.facebook.react.modules.network.CustomClientBuilder;
import com.facebook.react.modules.network.NetworkingModule;
import com.facebook.react.modules.network.ReactCookieJarContainer;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.net.SocketFactory;
import javax.net.ssl.SSLPeerUnverifiedException;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.CertificatePinner;
import okhttp3.Headers;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.internal.concurrent.TaskRunner;
import okhttp3.internal.http2.Header;
import okhttp3.internal.http2.Http2Connection;
import okhttp3.internal.http2.Http2Stream;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import okhttp3.tls.HandshakeCertificates;
import okhttp3.tls.HeldCertificate;
import okio.BufferedSink;
import okio.Okio;

// With the real NetworkingModule and OkHttp of React Native, and a server on this computer.
public class SecondTryTest {
    private static final JavaOnlyArray HEADERS = JavaOnlyArray.of(
            JavaOnlyArray.of("accept", "application/json"), JavaOnlyArray.of("x-codepush-sdk-version", "4.2.3"));

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private final MockWebServer server = new MockWebServer();
    private final HeldCertificate certificate = new HeldCertificate.Builder().addSubjectAlternativeName("localhost").build();
    private Router router;
    private RunningApp app;

    @Before
    public void start() throws IOException {
        server.useHttps(new HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory(), false);
        server.start(InetAddress.getByName("127.0.0.1"), 0);
        router = new Router(server.getPort());
        app = new RunningApp(folder.getRoot());
        useClient(app, createClient().build(), "app/1");
    }

    @After
    public void stop() throws IOException {
        NetworkingModule.setCustomClientBuilder(null);
        app.stop();
        router.close();
        server.shutdown();
    }

    // The client of an app, that trusts the server of the test.
    private OkHttpClient.Builder createClient() {
        HandshakeCertificates trusted = new HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate()).build();
        // Without limits, as React Native makes it.
        return new OkHttpClient.Builder()
                .connectTimeout(0, TimeUnit.MILLISECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .writeTimeout(0, TimeUnit.MILLISECONDS)
                .cookieJar(new ReactCookieJarContainer())
                .dns(host -> Arrays.asList(InetAddress.getByName("127.0.0.1")))
                .sslSocketFactory(trusted.sslSocketFactory(), trusted.trustManager());
    }

    private static void useClient(RunningApp app, OkHttpClient client, String userAgent) {
        app.reactContext.networkingModule = new NetworkingModule(app.reactContext, userAgent, client, null);
    }

    private String getUrl() {
        return "https://localhost:" + router.getPort() + "/update_check?app_version=1.0.0";
    }

    private FakePromise send(RunningApp app, int id) {
        FakePromise promise = new FakePromise();
        app.module.sendSecondTry(id, getUrl(), HEADERS, promise.create());
        return promise;
    }

    private static void assertAnswer(String body, FakePromise promise) throws InterruptedException {
        assertTrue("no answer", promise.endsWithin(12));
        assertNull(String.valueOf(promise.error), promise.error);
        assertNotNull("nothing was sent", promise.value);
        assertEquals(body, ((ReadableMap) promise.value).getString("body"));
    }

    // A request of the app over its own client, as fetch sends it.
    private CountDownLatch sendWith(OkHttpClient client) {
        CountDownLatch answer = new CountDownLatch(1);
        client.newCall(new Request.Builder().url(getUrl()).build()).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
            }

            @Override
            public void onResponse(Call call, Response response) {
                response.close();
                if (response.protocol() == Protocol.HTTP_2) {
                    answer.countDown();
                }
            }
        });
        return answer;
    }

    private void assertNoConnection() throws InterruptedException {
        for (int i = 0; i < 50 && !router.open.isEmpty(); i++) {
            Thread.sleep(20);
        }
        assertEquals("open connections", 0, router.open.size());
    }

    @Test
    public void getsAnAnswerWhenTheHttp2ConnectionOfTheAppIsDead() throws Exception {
        OkHttpClient client = createClient().build();
        useClient(app, client, "app/1");
        for (int i = 0; i < 3; i++) {
            server.enqueue(new MockResponse().setBody("answer"));
        }
        assertTrue(sendWith(client).await(5, TimeUnit.SECONDS));
        router.loseConnections();

        // The fault: a second fetch takes the dead connection again.
        CountDownLatch fetch = sendWith(client);
        assertAnswer("answer", send(app, 1));
        assertEquals("the answers of fetch that are missing", 1, fetch.getCount());
    }

    @Test
    public void getsAnAnswerWhenTheFirstAddressOfTheServerIsDead() throws Exception {
        InetAddress dead = InetAddress.getByName("192.0.2.1");
        useClient(app, createClient()
                .dns(host -> Arrays.asList(dead, InetAddress.getByName("127.0.0.1")))
                .socketFactory(new SocketsWithDeadAddress(dead))
                .build(), "app/1");
        server.enqueue(new MockResponse().setBody("answer"));

        assertAnswer("answer", send(app, 1));
    }

    @Test
    public void sendsTheSameRequestAsFetch() throws Exception {
        OkHttpClient client = createClient().build();
        useClient(app, client, "app/1");
        server.enqueue(new MockResponse().setBody("answer"));
        server.enqueue(new MockResponse().setBody("answer"));
        // sendRequest() needs the native library of React Native, so only the part that makes the headers.
        Method extractHeaders = NetworkingModule.class.getDeclaredMethod("extractHeaders", ReadableArray.class, ReadableMap.class);
        extractHeaders.setAccessible(true);
        Headers headers = (Headers) extractHeaders.invoke(app.reactContext.networkingModule, HEADERS, null);
        client.newCall(new Request.Builder().url(getUrl()).headers(headers).build()).execute().close();
        RecordedRequest first = server.takeRequest();

        assertAnswer("answer", send(app, 1));

        RecordedRequest second = server.takeRequest();
        assertEquals(first.getRequestLine(), second.getRequestLine());
        assertEquals(first.getHeaders(), second.getHeaders());
        assertEquals("app/1", second.getHeader("User-Agent"));
        assertEquals(0, second.getBodySize());
    }

    @Test
    public void refusesAServerThatTheAppRefuses() throws Exception {
        NetworkingModule.setCustomClientBuilder(builder -> builder.certificatePinner(
                new CertificatePinner.Builder().add("localhost", "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=").build()));
        server.enqueue(new MockResponse().setBody("answer"));

        FakePromise promise = send(app, 1);

        assertTrue(promise.endsWithin(5));
        assertTrue(String.valueOf(promise.error), promise.error instanceof SSLPeerUnverifiedException);
        assertEquals(0, server.getRequestCount());
    }

    @Test
    public void givesTheAnswerOfABusyServer() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(503).setBody("busy"));

        FakePromise promise = send(app, 1);

        assertAnswer("busy", promise);
        assertEquals(503, ((ReadableMap) promise.value).getInt("statusCode"));
    }

    @Test
    public void readsTheAnswerAsUtf8() throws Exception {
        server.enqueue(new MockResponse().setHeader("Content-Type", "application/json; charset=iso-8859-1").setBody("\u1ea1"));

        assertAnswer("\u1ea1", send(app, 1));
    }

    // A server can announce the length, and end the HTTP/2 stream in a later frame than the last byte.
    @Test
    public void waitsForTheEndOfTheStream() throws Exception {
        useClient(app, createClient().protocols(Arrays.asList(Protocol.H2_PRIOR_KNOWLEDGE)).build(), "app/1");
        try (ServerSocket lateServer = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            FakePromise promise = new FakePromise();
            app.module.sendSecondTry(1, "http://localhost:" + lateServer.getLocalPort() + "/", HEADERS, promise.create());
            Http2Connection connection = new Http2Connection.Builder(false, TaskRunner.INSTANCE)
                    .socket(lateServer.accept())
                    .listener(new Http2Connection.Listener() {
                        @Override
                        public void onStream(Http2Stream stream) throws IOException {
                            stream.writeHeaders(Arrays.asList(new Header(":status", "200"), new Header("content-length", "6")), false, true);
                            BufferedSink body = Okio.buffer(stream.getSink());
                            body.writeUtf8("answer").flush();
                            try {
                                Thread.sleep(300);
                            } catch (InterruptedException e) {
                                throw new InterruptedIOException();
                            }
                            body.close();
                        }
                    }).build();
            connection.start();

            assertAnswer("answer", promise);
            connection.close();
        }
    }

    @Test
    public void closesItsConnectionAfterTheAnswer() throws Exception {
        server.enqueue(new MockResponse().setBody("answer"));
        assertAnswer("answer", send(app, 1));
        assertNoConnection();

        // HTTP/1.1, where the connection is kept in another way.
        server.setProtocols(Arrays.asList(Protocol.HTTP_1_1));
        server.enqueue(new MockResponse().setBody("answer"));
        assertAnswer("answer", send(app, 2));
        assertNoConnection();
    }

    @Test
    public void stopsWhenItIsCancelled() throws Exception {
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        FakePromise first = send(app, 1);
        FakePromise second = send(app, 2);
        server.takeRequest();
        server.takeRequest();

        app.module.cancelSecondTry(1);
        assertTrue(first.endsWithin(5));
        assertNotNull(first.error);
        assertFalse("the other request ended too", second.endsWithin(1));

        // The React instance ends, for example with a restart for an update.
        app.module.invalidate();
        assertTrue(second.endsWithin(5));
        assertNoConnection();
    }

    @Test
    public void takesTheClientOfTheReactInstanceThatAsks() throws Exception {
        RunningApp other = new RunningApp(folder.newFolder());
        useClient(other, createClient().build(), "other/1");
        server.enqueue(new MockResponse().setBody("answer"));
        server.enqueue(new MockResponse().setBody("answer"));

        assertAnswer("answer", send(app, 1));
        assertAnswer("answer", send(other, 1));

        assertEquals("app/1", server.takeRequest().getHeader("User-Agent"));
        assertEquals("other/1", server.takeRequest().getHeader("User-Agent"));
        other.stop();
    }

    @Test
    public void asksForTheClientOnlyWhenItIsNeeded() {
        app.module.getConstants();
        app.module.cancelSecondTry(1);
        assertFalse(app.reactContext.askedModules.contains(NetworkingModule.class));
    }

    @Test
    public void sendsNothingWithoutTheClientOfTheApp() throws Exception {
        app.reactContext.networkingModule = null;

        FakePromise promise = send(app, 1);

        assertTrue(promise.endsWithin(5));
        assertTrue(promise.isResolved);
        assertNull(promise.value);
        assertEquals(0, server.getRequestCount());
    }

    // Fails with a version of React Native that changed these fields. Then the second try uses fetch in each app.
    @Test
    public void findsTheFieldsOfReactNative() throws Exception {
        assertNotNull(SecondTry.getOnlyField(NetworkingModule.class, OkHttpClient.class));
        assertNotNull(SecondTry.getOnlyField(NetworkingModule.class, CustomClientBuilder.class));
        assertNotNull(SecondTry.getOnlyField(NetworkingModule.class, String.class));
    }

    private static class NoClient {
        static final OkHttpClient CONSTANT = null;
        Object other;
    }

    private static class TwoClients {
        OkHttpClient first;
        static OkHttpClient second;
    }

    @Test(expected = NoSuchFieldException.class)
    public void refusesAModuleWithoutAClient() throws Exception {
        SecondTry.getOnlyField(NoClient.class, OkHttpClient.class);
    }

    @Test(expected = NoSuchFieldException.class)
    public void refusesAModuleWithTwoClients() throws Exception {
        SecondTry.getOnlyField(TwoClients.class, OkHttpClient.class);
    }

    // A connection to the dead address gets no reply. It waits until its limit, without one until it is closed.
    private static class SocketsWithDeadAddress extends SocketFactory {
        private final InetAddress dead;

        SocketsWithDeadAddress(InetAddress dead) {
            this.dead = dead;
        }

        @Override
        public Socket createSocket() {
            return new Socket() {
                @Override
                public void connect(SocketAddress address, int limit) throws IOException {
                    if (!((InetSocketAddress) address).getAddress().equals(dead)) {
                        super.connect(address, limit);
                        return;
                    }
                    try {
                        Thread.sleep(limit == 0 ? 60_000 : limit);
                    } catch (InterruptedException e) {
                        // The test is over.
                    }
                    throw new SocketTimeoutException("dead address");
                }
            };
        }

        @Override
        public Socket createSocket(String host, int port) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Socket createSocket(InetAddress host, int port) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) {
            throw new UnsupportedOperationException();
        }
    }
}
