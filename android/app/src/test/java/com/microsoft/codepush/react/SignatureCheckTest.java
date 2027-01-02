package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.facebook.react.bridge.JavaOnlyMap;
import com.facebook.react.bridge.ReadableMap;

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
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** With a public key in the build, only an update with a valid signature may reach the disk of the app. */
public class SignatureCheckTest {
    private static final String BUNDLE = "index.android.bundle";
    private static final String SIGNATURE = "CodePush/.codepushrelease";
    private static final String RS256 = "{\"alg\":\"RS256\",\"typ\":\"JWT\"}";
    private static final String OTHER_HASH = String.join("", Collections.nCopies(64, "b"));

    /** Runs when the public key is read, which is in the middle of the check. See the Base64 class of the tests. */
    public static Runnable duringTheCheck = () -> { };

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

    /** Keys, signatures and zip files from before a library was updated. The private keys do not exist any more. */
    @Test
    public void anUpdateThatWasSignedBeforeIsAccepted() throws Exception {
        for (String bits : Arrays.asList("2048", "4096")) {
            String hash = new String(resource("android-" + bits + ".hash"));
            String key = new String(resource("key-" + bits + ".pem"));

            download(resource("android-" + bits + ".zip"), hash, key);

            assertEquals(bits, "new", read(hash + "/CodePush/" + BUNDLE));
            assertEquals(bits, "/CodePush/" + BUNDLE, manager.getPackage(hash).getString("bundlePath"));
        }
    }

    @Test
    public void anUpdateThatWasSignedBeforeIsRefusedWithAnotherKey() throws Exception {
        String hash = new String(resource("android-2048.hash"));

        assertThrows(CodePushInvalidUpdateException.class,
                () -> download(resource("android-2048.zip"), hash, new String(resource("key-4096.pem"))));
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

    /** The signature comes with the update, so whoever sends the update chooses its text. */
    @Test
    public void aForgedSignatureIsRefused() throws Exception {
        Map<String, String> content = update("new");
        String hash = hashOf(content);
        String[] good = jwt(RS256, claims(hash), ours, "SHA256withRSA").split("\\.");
        String[] ofAnotherUpdate = jwt(RS256, claims(OTHER_HASH), ours, "SHA256withRSA").split("\\.");
        String text = good[0] + "." + good[1];
        String none = base64("{\"alg\":\"none\"}".getBytes()) + "." + good[1];
        String hs256 = base64("{\"alg\":\"HS256\"}".getBytes()) + "." + good[1];
        String foreignModulus = base64(((RSAPublicKey) foreign.getPublic()).getModulus().toByteArray());
        byte[] changed = Base64.getUrlDecoder().decode(good[2]);
        changed[changed.length - 1] ^= 1;

        Map<String, String> forged = new TreeMap<>();
        forged.put("empty", "");
        forged.put("no JWT", "signature");
        forged.put("no signature", text);
        forged.put("empty signature", text + ".");
        forged.put("algorithm none", none + ".");
        forged.put("algorithm none with a signature", none + "." + good[2]);
        forged.put("public key as the secret, text", hs256 + "." + hmac(publicKey().getBytes(), hs256));
        forged.put("public key as the secret, bytes", hs256 + "." + hmac(ours.getPublic().getEncoded(), hs256));
        forged.put("own key in the header", jwt("{\"alg\":\"RS256\",\"jwk\":{\"kty\":\"RSA\",\"e\":\"AQAB\",\"n\":\"" + foreignModulus + "\"}}",
                claims(hash), foreign, "SHA256withRSA"));
        forged.put("signature of another update", text + "." + ofAnotherUpdate[2]);
        forged.put("everything of another update", String.join(".", ofAnotherUpdate));
        forged.put("changed signature", text + "." + base64(changed));
        forged.put("short signature", text + "." + base64(Arrays.copyOf(changed, 10)));
        forged.put("zeros as the signature", text + "." + base64(new byte[256]));
        forged.put("signature that is not Base64", text + ".!");
        forged.put("other characters in the signature", text + ".+" + good[2]);
        forged.put("a fourth part", text + "." + good[2] + "." + good[2]);
        forged.put("a part in front", good[0] + "." + text + "." + good[2]);

        for (Map.Entry<String, String> entry : forged.entrySet()) {
            try {
                assertRefused(zip(withSignature(content, entry.getValue())), hash);
            } catch (AssertionError wrong) {
                throw new AssertionError(entry.getKey(), wrong);
            }
        }
        // The parts are right, so each refusal above has its own reason.
        download(zip(withSignature(content, text + "." + good[2])), hash, publicKey());
    }

    /** A mistake in the key of the build must not open the app for every update. */
    @Test
    public void aPublicKeyThatCannotBeReadRefusesEveryUpdate() throws Exception {
        Map<String, String> content = update("new");
        String hash = hashOf(content);
        byte[] good = ours.getPublic().getEncoded();
        byte[] changed = good.clone();
        changed[0] = 0;

        Map<String, String> keys = new TreeMap<>();
        keys.put("cut key", pem(Arrays.copyOf(good, good.length / 2)));
        keys.put("key with a changed byte", pem(changed));
        keys.put("EC key", pem(KeyPairGenerator.getInstance("EC").generateKeyPair().getPublic().getEncoded()));
        keys.put("private key", pem(ours.getPrivate().getEncoded()));
        keys.put("text", "the public key");
        keys.put("only the first and the last line", pem(new byte[0]));

        for (Map.Entry<String, String> key : keys.entrySet()) {
            for (Map<String, String> sent : Arrays.asList(content, sign(content, hash, ours), sign(content, hash, foreign))) {
                try {
                    assertRefused(zip(sent), hash, key.getValue());
                } catch (AssertionError wrong) {
                    throw new AssertionError(key.getKey(), wrong);
                }
            }
        }
    }

    /** The CLI signs with RS256 only. */
    @Test
    public void anotherAlgorithmIsRefusedAlsoWithTheRightKey() throws Exception {
        Map<String, String> content = update("new");
        String claims = claims(hashOf(content));

        for (String signature : new String[]{
                jwt("{\"alg\":\"RS384\"}", claims, ours, "SHA384withRSA"),
                jwt("{\"alg\":\"RS512\"}", claims, ours, "SHA512withRSA"),
                jwt(RS256, claims, ours, "SHA512withRSA"),
                jwt(RS256, claims, ours, "SHA1withRSA"),
                jwt("{\"alg\":\"RS512\"}", claims, ours, "SHA256withRSA"),
                jwt("{\"alg\":\"none\"}", claims, ours, "SHA256withRSA"),
                jwt("{}", claims, ours, "SHA256withRSA"),
                jwt("{\"alg\":\"RS256\",\"crit\":[\"b64\"],\"b64\":false}", claims, ours, "SHA256withRSA")}) {
            assertRefused(zip(withSignature(content, signature)), hashOf(content));
        }
    }

    /** Signed with the key of the app, but not in the form of the CLI. */
    @Test
    public void aSignatureWithoutTheHashIsRefused() throws Exception {
        Map<String, String> content = update("new");

        for (String claims : new String[]{"{\"claimVersion\":\"1.0.0\"}", "{\"contentHash\":null}", "{\"contentHash\":\"\"}", "{\"contentHash\":1}", "{\"contentHash\":[]}", "[]", "text", ""}) {
            assertRefused(zip(withSignature(content, jwt(RS256, claims, ours, "SHA256withRSA"))), hashOf(content));
        }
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

    /** Not a refusal, so it can be tried again. But nothing that was not checked may stay. */
    @Test
    public void aDownloadThatEndsEarlyLeavesNothing() throws Exception {
        Map<String, String> content = update("new");
        String hash = hashOf(content);
        byte[] body = zip(sign(content, hash, ours));
        Map<String, String> before = snapshot();

        for (String header : new String[]{"Content-Length: " + (body.length + 1) + "\r\n\r\n", "Transfer-Encoding: chunked\r\n\r\nffff\r\n"}) {
            Exception error = assertThrows(header, Exception.class, () -> serve(header, body, url -> download(url, hash, publicKey())));

            assertFalse(header, error instanceof CodePushInvalidUpdateException);
            assertEquals(header, before, snapshot());
        }
    }

    /** A folder with app.json counts as an update, also when nobody could clean up. */
    @Test
    public void anAppThatEndsDuringTheCheckLeavesNoMetadata() throws Exception {
        for (String extra : new String[]{"app.json", "hotcodepush.json"}) {
            Map<String, String> content = update(extra);
            String hash = hashOf(content);
            Map<String, String> signed = sign(content, hash, foreign);
            signed.put(extra, extra.equals("app.json")
                    ? "{\"packageHash\":\"" + hash + "\",\"bundlePath\":\"CodePush/" + BUNDLE + "\"}"
                    : "{\"deletedFiles\":[\"CodePush/old.png\"]}");
            Map<String, Boolean> seen = new TreeMap<>();
            duringTheCheck = () -> {
                File workingFolder = new File(files.getRoot(), "CodePush/unzipped").listFiles()[0];
                for (String name : new String[]{"CodePush/" + BUNDLE, "app.json"}) {
                    seen.put(name, new File(workingFolder, "update/" + name).exists());
                }
                seen.put("folder of the update", new File(files.getRoot(), "CodePush/" + hash).exists());
            };
            try {
                assertRefused(zip(signed), hash);
            } finally {
                duringTheCheck = () -> { };
            }

            assertEquals(extra, "{CodePush/" + BUNDLE + "=true, app.json=false, folder of the update=false}", seen.toString());
        }
    }

    /** An update that counts as failed is not downloaded again at each start. */
    @Test
    public void aRefusedUpdateCountsAsFailed() throws Exception {
        CodePush.overrideAppVersion("1.0.0");
        FakeAppContext context = new FakeAppContext(files.getRoot());
        SettingsManager settings = new SettingsManager(context);
        CodePush codePush = new CodePush("key", context) {
            @Override
            public String getPublicKey() {
                return publicKey();
            }

            @Override
            public String getAssetsBundleFileName() {
                return BUNDLE;
            }
        };
        CodePushNativeModule module = new CodePushNativeModule(new FakeReactContext(context), codePush, manager,
                new CodePushTelemetryManager(context), settings);
        Map<String, String> content = update("new");
        String hash = hashOf(content);
        byte[] cut = zip(sign(content, hash, ours));
        byte[] foreignSignature = zip(sign(content, hash, foreign));

        serve("Content-Length: " + (cut.length + 1) + "\r\n\r\n", cut, url -> download(module, url, hash));
        assertFalse("A broken connection is not a refusal", settings.isFailedHash(hash));

        serve("Content-Length: " + foreignSignature.length + "\r\n\r\n", foreignSignature, url -> download(module, url, hash));
        assertTrue(settings.isFailedHash(hash));

        serve("Content-Length: 5\r\n\r\n", "plain".getBytes(), url -> download(module, url, OTHER_HASH));
        assertTrue(settings.isFailedHash(OTHER_HASH));
    }

    /** CodePushVerifyUpdateHash accepts these updates in an app without a key. It says nothing about who made them. */
    @Test
    public void theHashSettingDoesNotReplaceTheSignature() throws Exception {
        manager.setVerifyUpdateHash(true);
        Map<String, String> content = update("new");
        String hash = hashOf(content);

        assertRefused("plain".getBytes(), sha256("plain"));
        assertRefused(zip(content), hash);
        assertRefused(zip(sign(content, hash, foreign)), hash);

        download(zip(sign(content, hash, ours)), hash, publicKey());
        assertEquals("new", read(hash + "/CodePush/" + BUNDLE));
    }

    /** Without a length only the zip itself shows that its end is missing. */
    @Test
    public void aCutDownloadWithoutALengthIsNotARefusalAndLeavesNothing() throws Exception {
        Map<String, String> content = update("new");
        String hash = hashOf(content);
        byte[] whole = zip(sign(content, hash, ours));
        Map<String, String> before = snapshot();

        for (int length = 0; length < whole.length; length += 7) {
            byte[] cut = Arrays.copyOf(whole, length);
            assertThrows("cut after " + length, IOException.class, () -> serve("\r\n", cut, url -> download(url, hash, publicKey())));
            assertEquals("cut after " + length, before, snapshot());
        }

        serve("\r\n", whole, url -> download(url, hash, publicKey()));
        assertEquals("new", read(hash + "/CodePush/" + BUNDLE));
    }

    /** The developer learns from the list, the log and the report why an update was refused. */
    @Test
    public void aRefusedUpdateIsKeptAndReportedWithItsReason() throws Exception {
        Map<String, String> content = update("new");
        Map<String, String> changed = sign(content, hashOf(content), ours);
        changed.put("CodePush/" + BUNDLE, "changed");
        Map<String, String> noBundle = new TreeMap<>();
        noBundle.put("CodePush/image.png", "image");

        assertRefusedWithReason("signature_missing", zip(content), hashOf(content));
        assertRefusedWithReason("signature_missing", "plain".getBytes(), OTHER_HASH);
        assertRefusedWithReason("signature_wrong", zip(sign(content, hashOf(content), foreign)), hashOf(content));
        assertRefusedWithReason("hash_wrong", zip(changed), hashOf(content));
        assertRefusedWithReason("not_a_package", zip(noBundle), hashOf(noBundle));
    }

    private void assertRefusedWithReason(String reason, byte[] body, String hash) throws Exception {
        RunningApp app = startAppWithKey();
        app.settings.removeFailedUpdates();

        serve("Content-Length: " + body.length + "\r\n\r\n", body, url -> download(app.module, url, hash));

        assertTrue(app.settings.isFailedHash(hash));
        assertEquals(reason, app.settings.getFailedUpdates().getJSONObject(0).optString("failedReason"));
        String words = SettingsManager.describeFailure(app.settings.getFailedUpdate(hash));
        assertTrue(words, words.contains("refused") && !words.contains("rolled back"));
        app.startAgain();
        FakePromise promise = new FakePromise();
        app.module.getNewStatusReport(promise.create());
        ReadableMap report = (ReadableMap) promise.value;
        assertEquals("DeploymentFailed", report.getString("status"));
        assertEquals(hash, report.getMap("package").getString("packageHash"));
        assertEquals(reason, report.getMap("package").getString("failedReason"));
        app.module.recordStatusReported(report);
        assertNull("Not counted for rollbackRetryOptions", app.settings.getLatestRollbackInfo());

        // With ignoreFailedUpdates: false it can come again. One phone reports it once.
        useTheKey(app);
        serve("Content-Length: " + body.length + "\r\n\r\n", body, url -> download(app.module, url, hash));
        assertNull(new CodePushTelemetryManager(app.context).getNextRollbackReport());
        assertEquals(2, app.settings.getFailedUpdate(hash).optInt("failedCount"));
        assertEquals(!reason.startsWith("signature"), app.settings.clearFailedUpdate(hash));
        assertEquals(reason.startsWith("signature"), app.settings.isFailedHash(hash));
        app.stop();
    }

    /** The refusal is an error for JavaScript. An exception that leaves the task stops the app. */
    @Test
    public void anUpdateWithoutAHashIsRejected() throws Exception {
        RunningApp app = startAppWithKey();
        FakePromise promise = new FakePromise();

        app.module.downloadUpdate(JavaOnlyMap.of("downloadUrl", "http://localhost/"), false, promise.create());

        assertTrue(promise.error instanceof CodePushInvalidUpdateException);
        assertEquals("Nothing to remember it by", 0, app.settings.getFailedUpdates().length());
        app.stop();
    }

    @Test
    public void aRefusedUpdateDoesNotChangeTheWaitingUpdate() throws Exception {
        RunningApp app = startAppWithKey();
        app.download("waiting");
        app.install("waiting", CodePushInstallMode.ON_NEXT_RESTART, 0);
        String record = app.settings.getPendingUpdate().toString();
        Map<String, String> before = snapshot();
        Map<String, String> content = update("new");
        String hash = hashOf(content);
        byte[] unsigned = zip(content);

        serve("Content-Length: " + unsigned.length + "\r\n\r\n", unsigned, url -> download(app.module, url, hash));

        assertTrue(app.settings.isFailedHash(hash));
        assertEquals(record, app.settings.getPendingUpdate().toString());
        assertEquals(before, snapshot());

        app.startAgain();
        assertTrue("The waiting update starts", app.codePush.didUpdate());
        app.settings.setLoadingUpdateHadScreen();
        app.startAgain();
        assertTrue("It is rolled back when it crashes", app.settings.isFailedHash("waiting"));
        assertEquals(installed, app.manager.getCurrentPackageHash());
        assertTrue(app.settings.isFailedHash(hash));
        app.stop();
    }

    /** An update with a valid signature that cannot be installed is not a failed update. */
    @Test
    public void aSignedUpdateThatCannotBeInstalledBringsTheWaitingUpdateBack() throws Exception {
        RunningApp app = startAppWithKey();
        app.download("waiting");
        app.install("waiting", CodePushInstallMode.ON_NEXT_RESTART, 0);
        String record = app.settings.getPendingUpdate().toString();
        Map<String, String> content = update("new");
        String hash = hashOf(content);
        download(zip(sign(content, hash, ours)), hash, publicKey());
        // The new codepush.json is written to this file first.
        File blocked = new File(files.getRoot(), "CodePush/codepush.json.new");
        assertTrue(new File(blocked, "folder").mkdirs());

        assertFalse(app.install(hash, CodePushInstallMode.ON_NEXT_RESTART, 0).isResolved);

        assertEquals(record, app.settings.getPendingUpdate().toString());
        assertEquals("waiting", app.manager.getCurrentPackageHash());
        assertEquals(installed, app.manager.getPreviousPackageHash());
        assertFalse(app.settings.isFailedHash(hash));
        app.stop();
    }

    /** The update of installAnUpdate() runs. */
    private RunningApp startAppWithKey() throws Exception {
        RunningApp app = new RunningApp(files.getRoot());
        app.download(installed);
        useTheKey(app);
        return app;
    }

    private void useTheKey(RunningApp app) {
        app.codePush = new CodePush("key", app.context) {
            @Override
            public String getPublicKey() {
                return publicKey();
            }

            @Override
            public String getAssetsBundleFileName() {
                return BUNDLE;
            }
        };
        app.createModule();
    }

    private static void download(CodePushNativeModule module, String url, String hash) {
        FakePromise promise = new FakePromise();
        module.downloadUpdate(JavaOnlyMap.of("packageHash", hash, "downloadUrl", url), false, promise.create());
        assertNotNull(promise.error);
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
        assertRefused(body, hash, publicKey());
    }

    private void assertRefused(byte[] body, String hash, String key) throws Exception {
        Map<String, String> before = snapshot();

        assertThrows(CodePushInvalidUpdateException.class, () -> download(body, hash, key));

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

    private static byte[] resource(String name) throws IOException {
        try (InputStream stream = SignatureCheckTest.class.getResourceAsStream("/signed-before-9.1.0/" + name)) {
            return stream.readAllBytes();
        }
    }

    private interface Client {
        void call(String url) throws Exception;
    }

    private void download(byte[] body, String hash, String publicKey) throws Exception {
        serve("Content-Length: " + body.length + "\r\n\r\n", body, url -> download(url, hash, publicKey));
    }

    private void download(String url, String hash, String publicKey) throws Exception {
        JSONObject update = new JSONObject().put("packageHash", hash).put("downloadUrl", url);
        manager.downloadPackage(update, BUNDLE, progress -> { }, publicKey);
    }

    private static void serve(String lastHeader, byte[] body, Client client) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            new Thread(() -> answer(server, lastHeader, body)).start();
            client.call("http://127.0.0.1:" + server.getLocalPort() + "/update");
        }
    }

    private static void answer(ServerSocket server, String lastHeader, byte[] body) {
        try (Socket socket = server.accept()) {
            InputStream request = socket.getInputStream();
            for (int newLines = 0; newLines < 2; ) {
                int next = request.read();
                newLines = next == '\n' ? newLines + 1 : next == '\r' ? newLines : 0;
            }
            OutputStream response = socket.getOutputStream();
            response.write(("HTTP/1.1 200 OK\r\nConnection: close\r\n" + lastHeader).getBytes());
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
        return withSignature(content, jwt(RS256, claims(hash), key, "SHA256withRSA"));
    }

    private static Map<String, String> withSignature(Map<String, String> content, String signature) {
        Map<String, String> signed = new TreeMap<>(content);
        signed.put(SIGNATURE, signature);
        return signed;
    }

    private static String claims(String hash) {
        return "{\"claimVersion\":\"1.0.0\",\"contentHash\":\"" + hash + "\",\"iat\":1798855019}";
    }

    private static String jwt(String header, String claims, KeyPair key, String algorithm) throws Exception {
        String text = base64(header.getBytes()) + "." + base64(claims.getBytes());
        Signature signature = Signature.getInstance(algorithm);
        signature.initSign(key.getPrivate());
        signature.update(text.getBytes());
        return text + "." + base64(signature.sign());
    }

    private static String hmac(byte[] secret, String text) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        return base64(mac.doFinal(text.getBytes()));
    }

    private static String base64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String publicKey() {
        return pem(ours.getPublic().getEncoded());
    }

    private static String pem(byte[] key) {
        return "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(key)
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
