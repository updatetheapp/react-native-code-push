package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.facebook.react.bridge.JavaOnlyMap;
import com.facebook.react.bridge.ReadableMap;
import com.facebook.react.common.JavascriptException;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

// The option CodePushReportErrors.
public class ReportErrorsTest {
    private static final String KEY = "CODE_PUSH_UPDATE_ERRORS";
    private static final String STACK = ", stack:\nrender@1:2345\nanonymous@12:7\n";

    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private Thread.UncaughtExceptionHandler handlerOfTheTests;
    // What the handler got that was there before the library.
    private final List<Throwable> errorsOfTheApp = new ArrayList<>();
    private final Thread.UncaughtExceptionHandler handlerOfTheApp = (thread, error) -> errorsOfTheApp.add(error);
    private RunningApp app;

    @Before
    public void startAnAppWithAHandler() {
        handlerOfTheTests = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(handlerOfTheApp);
        app = new RunningApp(files.getRoot());
        app.module.recordStatusReported(JavaOnlyMap.of("appVersion", "1.0.0"));
    }

    @After
    public void stopTheApp() {
        app.stop();
        Thread.setDefaultUncaughtExceptionHandler(handlerOfTheTests);
    }

    @Test
    public void theErrorOfAFailedUpdateIsInTheReport() throws Exception {
        startUpdate("broken");
        fail("TypeError: x is not a function" + STACK);
        assertEquals(System.currentTimeMillis(), savedError("broken").getLong("time"), 60000);
        startAgain();

        ReadableMap report = statusReport();

        assertEquals("DeploymentFailed", report.getString("status"));
        assertEquals("broken", report.getMap("package").getString("packageHash"));
        assertFailure(report, "reason", "crashed", "name", "TypeError", "message", "x is not a function",
                "stack", "render@index.android.bundle:1:2345\nanonymous@index.android.bundle:12:7");
    }

    @Test
    public void theErrorStaysUntilTheServerHasTheReport() throws Exception {
        startUpdate("broken");
        fail("Error: x" + STACK);
        startAgain();

        app.module.saveStatusReportForRetry(statusReport());
        startAgain();
        ReadableMap report = statusReport();
        assertEquals("x", report.getMap("failure").getString("message"));

        app.module.recordStatusReported(report);
        assertNull(stored());
    }

    // An app that does not know the option must not see any difference.
    @Test
    public void withoutTheOptionNothingIsCaughtOrSaved() throws Exception {
        for (String value : new String[]{null, "false", ""}) {
            if (value != null) {
                app.context.strings.put("CodePushReportErrors", value);
            }
            startWithoutTouchingTheOption("broken" + value);
            assertSame(handlerOfTheApp, Thread.getDefaultUncaughtExceptionHandler());
            fail("Error: x" + STACK);
            assertNull(stored());
            startAgain();

            ReadableMap report = statusReport();
            assertEquals(new HashSet<>(Arrays.asList("package", "status")), report.toHashMap().keySet());
            assertEquals("no_start", report.getMap("package").getString("failedReason"));
            app.module.recordStatusReported(report);
        }
    }

    @Test
    public void theErrorsGoAwayWhenTheOptionIsGone() throws Exception {
        startUpdate("broken");
        fail("Error: x" + STACK);
        assertNotNull(stored());
        app.context.strings.clear();

        startAgain();

        assertNull(stored());
        assertFalse(statusReport().hasKey("failure"));
    }

    @Test
    public void theHandlerOfTheAppGetsTheSameErrorOnce() throws Exception {
        startUpdate("broken");

        Throwable first = fail("Error: first" + STACK);
        Throwable second = fail("Error: second" + STACK);

        assertEquals(Arrays.asList(first, second), errorsOfTheApp);
        assertEquals("first", savedError("broken").getString("message"));
    }

    // As a crash reporter does, which starts after the library.
    @Test
    public void aHandlerThatComesLaterGetsTheErrorOnceToo() throws Exception {
        startUpdate("broken");
        Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
        List<Throwable> errorsOfTheReporter = new ArrayList<>();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            errorsOfTheReporter.add(error);
            before.uncaughtException(thread, error);
        });
        startAnotherInstance();

        Throwable error = fail("Error: x" + STACK);

        assertEquals(Collections.singletonList(error), errorsOfTheReporter);
        assertEquals(Collections.singletonList(error), errorsOfTheApp);
        assertEquals("x", savedError("broken").getString("message"));
    }

    @Test
    public void anUpdateThatIsReadyHasNoError() throws Exception {
        startUpdate("good");
        fail("Error: early" + STACK);
        assertNotNull(stored());

        app.module.notifyApplicationReady(new FakePromise().create());
        assertNull(stored());

        fail("Error: late" + STACK);
        assertNull(stored());
    }

    // The update waits for a restart. The error is not from it.
    @Test
    public void theErrorOfTheStoreBundleIsNotSaved() throws Exception {
        turnOn();
        app.download("waits");
        app.install("waits", CodePushInstallMode.ON_NEXT_RESTART, 0);

        fail("Error: x" + STACK);

        assertNull(stored());
        assertEquals(1, errorsOfTheApp.size());
    }

    @Test
    public void onlyAnErrorOfJavaScriptIsSaved() throws Exception {
        startUpdate("broken");

        fail(new IllegalStateException("Error: x" + STACK));
        assertNull(stored());

        // React Native puts some errors into another one.
        fail(new RuntimeException(new JavascriptException("Error: x" + STACK)));
        assertEquals("x", savedError("broken").getString("message"));
    }

    @Test
    public void theErrorGoesAwayWhenAnotherUpdateIsInstalled() throws Exception {
        startUpdate("broken");
        fail("Error: x" + STACK);
        app.download("next");

        app.install("next", CodePushInstallMode.ON_NEXT_RESTART, 0);

        assertNull(stored());
    }

    // The limit is in the middle of a character of two units.
    @Test
    public void aLongErrorIsCut() throws Exception {
        startUpdate("broken");
        fail("Error: " + repeat("m", 499) + repeat("\uD83D\uDE00", 100000) + ", stack:\n" + repeat("f@1:2\n", 100000));

        JSONObject error = savedError("broken");
        assertEquals(repeat("m", 499), error.getString("message"));
        assertEquals(20, error.getString("stack").split("\n").length);
    }

    @Test
    public void aLongStackIsCut() throws Exception {
        startUpdate("broken");
        fail("Error: x, stack:\n" + repeat(repeat("f", 1000) + "@1:2\n", 20));

        assertEquals(4000, savedError("broken").getString("stack").length());
    }

    // React Native writes this when the bundle did not run to its end, for example with a syntax error in the first line.
    @Test
    public void anErrorBeforeTheFirstLineIsSaved() throws Exception {
        startUpdate("broken");
        fail("[runtime not ready]: SyntaxError: 1:1:invalid expression" + STACK);

        assertEquals("SyntaxError", savedError("broken").getString("name"));
        assertEquals("1:1:invalid expression", savedError("broken").getString("message"));
    }

    @Test
    public void anErrorWithoutANameOrAStackIsSaved() throws Exception {
        startUpdate("broken");
        fail("it broke: badly");

        assertEquals("Error", savedError("broken").getString("name"));
        assertEquals("it broke: badly", savedError("broken").getString("message"));
        assertFalse(savedError("broken").has("stack"));

        startAgain();
        // What is not known is left out, as on iOS.
        assertFailure(statusReport(), "reason", "crashed", "name", "Error", "message", "it broke: badly");
    }

    @Test
    public void framesWithoutALineOrWithTheirOwnFileAreKept() throws Exception {
        startUpdate("broken");
        fail("Error: x, stack:\napply@-1\nload@seg-3.js:4:5\nat@home@1:2\nno frame\n");

        assertEquals("apply@::\nload@seg-3.js:4:5\nat@home@index.android.bundle:1:2\nno frame", savedError("broken").getString("stack"));
    }

    @Test
    public void theFoldersOfTheAppAreNotSaved() throws Exception {
        startUpdate("broken");
        fail("Error: see https://a.test/b/c\n    at App (/data/user/0/app/files/CodePush/x/index.android.bundle:1:2)" + STACK);

        assertEquals("see https://a.test/b/c\n    at App (index.android.bundle:1:2)", savedError("broken").getString("message"));
    }

    // The same texts and results as in the tests for iOS.
    @Test
    public void onlyTheFoldersOfABundleAreRemoved() {
        String[][] texts = {
                {"", ""},
                {"no path", "no path"},
                {"/app.jsbundle", "/app.jsbundle"},
                {"a bundle and /var/ID/x.png", "a bundle and /var/ID/x.png"},
                {"/var/ID/x.bundle/image.png", "x.bundle/image.png"},
                {"/a/one.bundle /b/two.bundle", "two.bundle"},
                {"/a/one.bundle\n/b/two.bundle", "one.bundle\ntwo.bundle"},
                {"at file:///a/x.bundle:1 and /b/y.bundle:2", "at x.bundle:1 and y.bundle:2"},
                {"file:///x.bundle", "file:x.bundle"},
        };
        for (String[] text : texts) {
            assertEquals(text[1], UpdateErrors.withoutFolders(text[0]));
        }
    }

    @Test
    public void theFoldersAreTheOnesOfThePattern() {
        Pattern pattern = Pattern.compile("(file://)?/[^\\n():]*/(?=[^/\\n():]*bundle)");
        String[] parts = {"/", "/", "/", "bundle", "bundl", "file:", "file://", ":", "(", ")", "\n", "a", " "};
        Random random = new Random(1);
        for (int i = 0; i < 100000; i++) {
            StringBuilder text = new StringBuilder();
            for (int length = random.nextInt(14); length > 0; length--) {
                text.append(parts[random.nextInt(parts.length)]);
            }
            assertEquals(text.toString(), pattern.matcher(text).replaceAll(""), UpdateErrors.withoutFolders(text.toString()));
        }
    }

    // A phone is much slower than a computer, and the handler of the app waits for one second only. The limit here is
    // far above what the search takes, and far below what it took with the pattern.
    @Test
    public void aTextFullOfSlashesIsSearchedAtOnce() {
        for (String part : new String[]{"/", "/b", "/bundl", "/bundle", "file:///", ":/", "x"}) {
            String text = repeat(part, 20000 / part.length());
            long start = System.nanoTime();
            UpdateErrors.withoutFolders(text);
            long millis = (System.nanoTime() - start) / 1000000;
            assertTrue(part + " took " + millis + " ms", millis < 100);
        }
    }

    // The app waits for the search, so a very long message is cut before it. The bundle here comes after the cut.
    @Test
    public void onlyTheFirst20000CharactersAreSearched() throws Exception {
        startUpdate("broken");
        fail("Error: /" + repeat("a", 20000) + "/index.android.bundle" + STACK);

        assertEquals("/" + repeat("a", 499), savedError("broken").getString("message"));
    }

    // The cut before the search must not leave the start of a path. Many lines are short without their folders.
    @Test
    public void aPathAcrossTheCutIsNotSaved() throws Exception {
        String line = "/mnt/expand/57f8f4bc-abf4-655f-bf67-946fc0f9f25b/user/0/com.example.a.long.name.of.the.application.production/files/CodePush/"
                + repeat("a", 64) + "/CodePush/index.android.bundle:1:2\n";
        startUpdate("broken");
        for (int i = 0; i < line.length(); i += 3) {
            app.context.fakePreferences.stored.remove(KEY);
            fail("Error: " + repeat("x", i) + "\n" + repeat(line, 200) + STACK);
            String message = savedError("broken").getString("message");
            assertFalse(message, message.contains("/"));
        }
    }

    // For example the process for push messages started the update.
    @Test
    public void anErrorInAnotherProcessThanTheOneOfTheUpdateIsNotSaved() throws Exception {
        startUpdate("broken");
        JSONObject pendingUpdate = app.settings.getPendingUpdate();
        app.settings.savePendingUpdate(pendingUpdate.put("processId", pendingUpdate.getInt("processId") + 1));

        fail("Error: x" + STACK);

        assertNull(stored());
    }

    // A debug build runs its own bundle when the app was built again, and the update keeps its record.
    @Test
    public void anErrorOfTheBundleInTheAppIsNotSavedWhileTheUpdateHasARecord() throws Exception {
        turnOn();
        app.download("old");
        app.install("old", CodePushInstallMode.ON_NEXT_RESTART, 0);
        app.stop();
        app.context.buildTime = "2";
        app.codePush = new CodePush("key", app.context, true);
        app.createModule();
        CodePush.getJSBundleFile();
        assertTrue(app.settings.getPendingUpdate().getBoolean("isLoading"));

        fail("Error: x" + STACK);

        assertNull(stored());
    }

    @Test
    public void clearUpdatesRemovesTheError() throws Exception {
        startUpdate("broken");
        fail("Error: x" + STACK);
        assertNotNull(stored());

        app.codePush.clearUpdates();

        assertNull(stored());
    }

    // React Native can hand on one error on two ways. With a slow disk the app would wait twice.
    @Test
    public void theSameErrorIsSavedOnlyOnce() throws Exception {
        startUpdate("broken");
        AtomicInteger writes = new AtomicInteger();
        app.context.fakePreferences.beforeWrite = () -> {
            writes.incrementAndGet();
            throw new IllegalStateException("No space left on device");
        };

        Throwable error = fail("Error: x" + STACK);
        fail(new RuntimeException(error));

        assertEquals(1, writes.get());
        assertEquals(2, errorsOfTheApp.size());
    }

    // A second process can be faster, and then the rollback is not on the list any more.
    @Test
    public void theReportForTheRetryDoesNotKeepTheError() throws Exception {
        startUpdate("broken");
        fail("Error: secret" + STACK);
        startAgain();
        ReadableMap report = statusReport();
        app.module.recordStatusReported(report);

        app.module.saveStatusReportForRetry(report);

        assertFalse(app.context.fakePreferences.stored.toString().contains("secret"));
        JSONObject retry = new JSONObject(app.context.fakePreferences.stored.get("CODE_PUSH_RETRY_DEPLOYMENT_REPORT"));
        assertEquals("DeploymentFailed", retry.getString("status"));
        assertEquals("broken", retry.getJSONObject("package").getString("packageHash"));
        assertFalse(retry.has("failure"));
    }

    // The app waits for the disk all the same, and its handler sees the thread as it was.
    @Test
    public void anErrorOfAnInterruptedThreadIsSaved() throws Exception {
        List<Boolean> wasInterrupted = new ArrayList<>();
        List<Boolean> wasSaved = new ArrayList<>();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            wasInterrupted.add(Thread.currentThread().isInterrupted());
            wasSaved.add(stored() != null);
        });
        startUpdate("broken");
        app.context.fakePreferences.beforeWrite = () -> {
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        };

        Thread.currentThread().interrupt();
        fail("Error: x" + STACK);
        boolean isInterrupted = Thread.interrupted();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.getName().equals("CodePushSaveError")) {
                thread.join();
            }
        }

        assertTrue(isInterrupted);
        assertEquals(Collections.singletonList(true), wasInterrupted);
        assertEquals(Collections.singletonList(true), wasSaved);
    }

    // For example a crash in native code.
    @Test
    public void anEndWithoutAnErrorHasOnlyTheReason() throws Exception {
        startUpdate("broken");
        startAgain();

        assertFailure(statusReport(), "reason", "no_start");
    }

    // JavaScript can take the update off the list before the server has the report.
    @Test
    public void withoutTheListTheErrorTellsTheReason() throws Exception {
        startUpdate("broken");
        fail("Error: x" + STACK);
        startAgain();
        app.settings.removeFailedUpdates();
        assertEquals("crashed", statusReport().getMap("failure").getString("reason"));

        app.module.recordStatusReported(JavaOnlyMap.of("status", "DeploymentFailed", "package", JavaOnlyMap.of("packageHash", "broken")));
        startUpdate("silent");
        startAgain();
        app.settings.removeFailedUpdates();
        assertFalse(statusReport().hasKey("failure"));
    }

    @Test
    public void aFullDiskDoesNotHideTheErrorOfTheApp() throws Exception {
        startUpdate("broken");
        app.context.fakePreferences.beforeWrite = () -> {
            throw new IllegalStateException("No space left on device");
        };

        Throwable error = fail("Error: x" + STACK);

        assertEquals(Collections.singletonList(error), errorsOfTheApp);
    }

    @Test
    public void brokenDataDoesNotHideTheErrorOfTheApp() throws Exception {
        startUpdate("broken");
        app.context.fakePreferences.stored.put(KEY, "no json");

        Throwable error = fail("Error: x" + STACK);

        assertEquals(Collections.singletonList(error), errorsOfTheApp);
        assertEquals("x", savedError("broken").getString("message"));
    }

    @Test(timeout = 20000)
    public void aDiskThatDoesNotAnswerDoesNotHoldTheErrorOfTheApp() throws Exception {
        startUpdate("broken");
        CountDownLatch diskAnswers = new CountDownLatch(1);
        app.context.fakePreferences.beforeWrite = () -> {
            try {
                diskAnswers.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        };

        // Without a limit this would never return.
        Throwable error = fail("Error: x" + STACK);

        assertEquals(Collections.singletonList(error), errorsOfTheApp);
        assertNull(stored());
        // The thread that saves must not go on during the next test.
        diskAnswers.countDown();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.getName().equals("CodePushSaveError")) {
                thread.join();
            }
        }
        assertEquals("x", savedError("broken").getString("message"));
    }

    private void turnOn() {
        app.context.strings.put("CodePushReportErrors", "true");
        startAgain();
    }

    private void startUpdate(String hash) throws IOException {
        turnOn();
        startWithoutTouchingTheOption(hash);
    }

    // The first start of an update, with a screen.
    private void startWithoutTouchingTheOption(String hash) throws IOException {
        app.download(hash);
        app.install(hash, CodePushInstallMode.ON_NEXT_RESTART, 0);
        startAgain();
        app.settings.setLoadingUpdateHadScreen();
    }

    private void startAgain() {
        app.startAgain();
        CodePush.getJSBundleFile();
    }

    // The app templates of some versions of React Native build one for each call of getReactHost().
    private void startAnotherInstance() {
        new CodePush("key", app.context);
    }

    private Throwable fail(String message) {
        return fail(new JavascriptException(message));
    }

    private Throwable fail(Throwable error) {
        Thread.getDefaultUncaughtExceptionHandler().uncaughtException(Thread.currentThread(), error);
        return error;
    }

    private String stored() {
        return app.context.fakePreferences.stored.get(KEY);
    }

    private JSONObject savedError(String hash) throws JSONException {
        assertNotNull("Nothing was saved", stored());
        return new JSONObject(stored()).getJSONObject(hash);
    }

    private ReadableMap statusReport() {
        FakePromise promise = new FakePromise();
        app.module.getNewStatusReport(promise.create());
        assertTrue(promise.isResolved);
        return (ReadableMap) promise.value;
    }

    private static void assertFailure(ReadableMap report, Object... expected) {
        assertEquals(JavaOnlyMap.of(expected).toHashMap(), report.getMap("failure").toHashMap());
    }

    private static String repeat(String text, int times) {
        return String.join("", Collections.nCopies(times, text));
    }
}
