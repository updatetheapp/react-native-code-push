package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** With a public key in the build, only an update with a valid signature may reach the disk of the app. */
public class SignatureCheckTest {
    private static final String BUNDLE = "index.android.bundle";
    private static final String SIGNATURE = "CodePush/.codepushrelease";
    private static final String OTHER_HASH = String.join("", Collections.nCopies(64, "b"));

    private static KeyPair ours;
    private static KeyPair foreign;

    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private CodePushUpdateManager manager;
    private String installed;

    @BeforeClass
    public static void createKeys() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        ours = generator.generateKeyPair();
        foreign = generator.generateKeyPair();
    }

    @Before
    public void installAnUpdate() throws Exception {
        manager = new CodePushUpdateManager(files.getRoot().getPath());
        Map<String, String> content = update("installed");
        content.put("CodePush/old.png", "old image");
        installed = hashOf(content);
        for (Map.Entry<String, String> file : content.entrySet()) {
            write(installed + "/" + file.getKey(), file.getValue());
        }
        write(installed + "/app.json", new JSONObject().put("packageHash", installed).put("bundlePath", "CodePush/" + BUNDLE).toString());
        write("codepush.json", new JSONObject().put("currentPackage", installed).toString());
    }

    @Test
    public void withoutAKeyAPlainBundleIsStillAccepted() throws Exception {
        download("plain".getBytes(), OTHER_HASH, null);

        assertEquals("plain", read(OTHER_HASH + "/" + BUNDLE));
    }

    @Test
    public void withoutAKeyAnUnsignedZipIsStillAccepted() throws Exception {
        Map<String, String> content = update("new");

        download(zip(content), hashOf(content), null);

        assertEquals("/CodePush/" + BUNDLE, manager.getPackage(hashOf(content)).getString("bundlePath"));
    }

    @Test
    public void aSignedUpdateIsAccepted() throws Exception {
        Map<String, String> content = update("new");
        String hash = hashOf(content);

        download(zip(sign(content, hash, ours)), hash, publicKey());

        assertEquals("/CodePush/" + BUNDLE, manager.getPackage(hash).getString("bundlePath"));
        assertEquals("new", read(hash + "/CodePush/" + BUNDLE));
    }

    @Test
    public void aSignedDiffIsAccepted() throws Exception {
        Map<String, String> result = update("new");
        String hash = hashOf(result);
        Map<String, String> diff = sign(result, hash, ours);
        diff.put("hotcodepush.json", "{\"deletedFiles\":[\"CodePush/old.png\"]}");

        download(zip(diff), hash, publicKey());

        assertEquals("new", read(hash + "/CodePush/" + BUNDLE));
        assertEquals("/CodePush/" + BUNDLE, manager.getPackage(hash).getString("bundlePath"));
    }

    @Test
    public void aPlainBundleIsRefused() throws Exception {
        assertRefused("plain".getBytes(), OTHER_HASH);
        assertFalse(new File(files.getRoot(), "CodePush/download.zip").exists());
    }

    @Test
    public void aZipBehindOtherBytesIsRefused() throws Exception {
        Map<String, String> content = update("new");
        String hash = hashOf(content);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.write("evil();//".getBytes());
        bytes.write(zip(sign(content, hash, ours)));

        assertRefused(bytes.toByteArray(), hash);
    }

    @Test
    public void anUnsignedZipIsRefused() throws Exception {
        Map<String, String> content = update("new");

        assertRefused(zip(content), hashOf(content));
    }

    @Test
    public void aSignatureOfAnotherKeyIsRefused() throws Exception {
        Map<String, String> content = update("new");
        String hash = hashOf(content);

        assertRefused(zip(sign(content, hash, foreign)), hash);
    }

    @Test
    public void aChangedFileIsRefused() throws Exception {
        Map<String, String> content = update("new");
        String hash = hashOf(content);
        Map<String, String> signed = sign(content, hash, ours);
        signed.put("CodePush/" + BUNDLE, "changed");

        assertRefused(zip(signed), hash);
        assertRefused(zip(signed), hashOf(signed));
    }

    @Test
    public void aDiffThatChangesMoreThanSignedIsRefused() throws Exception {
        Map<String, String> content = update("new");
        String hash = hashOf(content);
        Map<String, String> diff = sign(content, hash, ours);
        diff.put("hotcodepush.json", "{\"deletedFiles\":[]}");

        assertRefused(zip(diff), hash);
    }

    /** The hash leaves these files out, so the signature says nothing about a bundle there. */
    @Test
    public void aBundleOutsideTheSignedFilesNeverRuns() throws Exception {
        List<String> accepted = new ArrayList<>();
        for (String folder : new String[]{"__MACOSX", ".DS_Store", ".codepushrelease", "CodePush/.DS_Store", "CodePush/a/.DS_Store", "CodePush/a/.codepushrelease"}) {
            Map<String, String> content = update("new");
            String hash = hashOf(content);
            Map<String, String> signed = sign(content, hash, ours);
            signed.put(folder + "/" + BUNDLE, "evil");
            try {
                download(zip(signed), hash, publicKey());
            } catch (CodePushInvalidUpdateException refused) {
                continue;
            }
            if (!read(hash + "/" + manager.getPackage(hash).getString("bundlePath")).equals("new")) {
                accepted.add(folder);
            }
        }

        assertEquals(Collections.emptyList(), accepted);
    }

    /** The server names the hash, and the hash is the folder. It must not point into an installed update. */
    @Test
    public void aHashThatIsAPathDoesNotTouchTheInstalledUpdate() throws Exception {
        Map<String, String> evil = new TreeMap<>();
        evil.put(BUNDLE, "evil");

        assertRefused(zip(evil), installed + "/CodePush");
        assertRefused("evil".getBytes(), installed + "/CodePush");
        assertRefused("evil".getBytes(), "..");
        assertRefused("evil".getBytes(), "");
    }

    /** A folder with app.json counts as an update, for example as the target of a rollback. */
    @Test
    public void aRefusedUpdateLeavesNoMetadataOfItsOwn() throws Exception {
        Map<String, String> content = new TreeMap<>();
        content.put("evil.js", "evil");
        content.put("app.json", "{\"packageHash\":\"" + OTHER_HASH + "\",\"bundlePath\":\"evil.js\"}");

        assertRefused(zip(content), OTHER_HASH);
    }

    @Test
    public void aDiffCannotDeleteOutsideItsOwnFolder() throws Exception {
        for (String name : new String[]{"../" + installed + "/app.json", "CodePush/../../codepush.json", "../" + installed + "/CodePush/old.png", ""}) {
            Map<String, String> content = update("new");
            String hash = hashOf(content);
            Map<String, String> diff = sign(content, hash, ours);
            diff.put("hotcodepush.json", new JSONObject().put("deletedFiles", new JSONArray().put("CodePush/old.png").put(name)).toString());

            assertRefused(zip(diff), hash);

            Map<String, String> before = snapshot();
            assertThrows(name, CodePushInvalidUpdateException.class, () -> download(zip(diff), hash, null));
            FileUtils.deleteDirectoryAtPath(new File(files.getRoot(), "CodePush/unzipped").getPath());
            assertEquals(name, before, snapshot());
        }
    }

    @Test
    public void aZipEntryOutsideTheFolderIsRefused() throws Exception {
        Map<String, String> content = update("new");
        String hash = hashOf(content);
        Map<String, String> signed = sign(content, hash, ours);
        signed.put("../" + installed + "/CodePush/" + BUNDLE, "evil");

        assertRefused(zip(signed), hash);
    }

    /** ZipInputStream does not read the attributes that make an entry a link. */
    @Test
    public void aLinkInAZipBecomesAnOrdinaryFile() throws Exception {
        Map<String, String> content = update("new");
        content.put("CodePush/link", "../../" + installed);
        String hash = hashOf(content);

        download(withLink(zip(sign(content, hash, ours)), "CodePush/link"), hash, publicKey());

        File link = new File(files.getRoot(), "CodePush/" + hash + "/CodePush/link");
        assertFalse(Files.isSymbolicLink(link.toPath()));
        assertEquals("../../" + installed, read(hash + "/CodePush/link"));
    }

    /** Marks the entry as a symbolic link of Unix in the directory at the end of the zip file. */
    private static byte[] withLink(byte[] zip, String name) {
        String bytes = new String(zip, StandardCharsets.ISO_8859_1);
        int entry = bytes.lastIndexOf(name) - 46;
        assertEquals("PK\u0001\u0002", bytes.substring(entry, entry + 4));
        zip[entry + 5] = 3;
        zip[entry + 40] = (byte) 0xff;
        zip[entry + 41] = (byte) 0xa1;
        return zip;
    }

    private void assertRefused(byte[] body, String hash) throws Exception {
        Map<String, String> before = snapshot();

        assertThrows(CodePushInvalidUpdateException.class, () -> download(body, hash, publicKey()));

        assertEquals("nothing may be left on the disk", before, snapshot());
        assertEquals(installed, manager.getCurrentPackageHash());
        assertEquals("installed", new String(Files.readAllBytes(new File(manager.getCurrentPackageBundlePath(BUNDLE)).toPath())));
    }

    private Map<String, String> snapshot() throws IOException {
        Map<String, String> content = new TreeMap<>();
        addFiles(files.getRoot(), content);
        return content;
    }

    private void addFiles(File folder, Map<String, String> content) throws IOException {
        for (File file : folder.listFiles()) {
            if (file.isDirectory()) {
                content.put(file.getPath(), "folder");
                addFiles(file, content);
            } else {
                content.put(file.getPath(), new String(Files.readAllBytes(file.toPath())));
            }
        }
    }

    private void download(byte[] body, String hash, String publicKey) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread answer = new Thread(() -> answer(server, body));
            answer.start();
            JSONObject update = new JSONObject()
                    .put("packageHash", hash)
                    .put("downloadUrl", "http://127.0.0.1:" + server.getLocalPort() + "/update");
            manager.downloadPackage(update, BUNDLE, progress -> { }, publicKey);
        }
    }

    private static void answer(ServerSocket server, byte[] body) {
        try (Socket socket = server.accept()) {
            InputStream request = socket.getInputStream();
            for (int newLines = 0; newLines < 2; ) {
                int next = request.read();
                newLines = next == '\n' ? newLines + 1 : next == '\r' ? newLines : 0;
            }
            OutputStream response = socket.getOutputStream();
            response.write(("HTTP/1.1 200 OK\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n").getBytes());
            response.write(body);
            response.flush();
        } catch (IOException closed) {
            // The update was refused before the download.
        }
    }

    private static Map<String, String> update(String bundle) {
        Map<String, String> content = new TreeMap<>();
        content.put("CodePush/" + BUNDLE, bundle);
        content.put("CodePush/drawable/logo.png", "image");
        return content;
    }

    private static Map<String, String> sign(Map<String, String> content, String hash, KeyPair key) throws Exception {
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256),
                new JWTClaimsSet.Builder().claim("claimVersion", "1.0.0").claim("contentHash", hash).build());
        jwt.sign(new RSASSASigner(key.getPrivate()));
        Map<String, String> signed = new TreeMap<>(content);
        signed.put(SIGNATURE, jwt.serialize());
        return signed;
    }

    private static String publicKey() {
        return "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(ours.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";
    }

    /** The hash as the CLI builds it. */
    private static String hashOf(Map<String, String> content) throws Exception {
        List<String> manifest = new ArrayList<>();
        for (Map.Entry<String, String> file : content.entrySet()) {
            if (!file.getKey().equals(SIGNATURE)) {
                manifest.add(file.getKey() + ":" + sha256(file.getValue()));
            }
        }
        Collections.sort(manifest);
        return sha256(new JSONArray(manifest).toString().replace("\\/", "/"));
    }

    private static String sha256(String content) throws Exception {
        return String.format("%064x", new BigInteger(1, MessageDigest.getInstance("SHA-256").digest(content.getBytes())));
    }

    private static byte[] zip(Map<String, String> content) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, String> file : content.entrySet()) {
                zip.putNextEntry(new ZipEntry(file.getKey()));
                zip.write(file.getValue().getBytes());
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private String read(String path) throws IOException {
        return new String(Files.readAllBytes(new File(files.getRoot(), "CodePush/" + path).toPath()));
    }

    private void write(String path, String content) throws IOException {
        File file = new File(files.getRoot(), "CodePush/" + path);
        file.getParentFile().mkdirs();
        Files.write(file.toPath(), content.getBytes());
    }
}
