package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

// The small store for the JavaScript of the library.
public class LibraryValuesTest {
    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private RunningApp app;

    @Before
    public void startTheApp() {
        app = new RunningApp(files.getRoot());
    }

    @After
    public void stopTheApp() {
        app.stop();
    }

    @Test
    public void aValueIsThereInTheNextProcess() {
        assertNull(get("a"));
        assertEquals(true, set("a", "1"));
        assertEquals(true, set("b", ""));
        assertEquals(true, set("a", "\uD83D\uDE00 \"2\"\n"));

        app.startAgain();

        assertEquals("\uD83D\uDE00 \"2\"\n", get("a"));
        assertEquals("", get("b"));
        assertNull(get("c"));
        assertNull(get(null));
    }

    @Test
    public void nullTakesAValueOut() {
        set("a", "1");

        assertEquals(true, set("a", null));
        assertEquals(true, set("never there", null));

        assertNull(get("a"));
    }

    @Test
    public void whatIsTooLongIsRefusedAndChangesNothing() {
        assertEquals(true, set(repeat(64), repeat(4096)));
        assertEquals(false, set(repeat(64), repeat(4097)));
        assertEquals(false, set(repeat(65), "1"));
        assertEquals(false, set("", "1"));
        assertEquals(false, set(null, "1"));

        assertEquals(repeat(4096), get(repeat(64)));
        assertNull(get(repeat(65)));
        assertNull(get(""));
    }

    // The file of the preferences cannot keep it, so the next start would read another text.
    @Test
    public void halfOfACharacterIsRefused() {
        for (String half : new String[]{"\uD83D", "a\uDE00", "\uDE00\uD83D"}) {
            assertEquals(false, set("a", half));
            assertEquals(false, set(half, "1"));
        }
        assertNull(get("a"));
    }

    @Test
    public void thereAreAtMost50Keys() {
        for (int i = 0; i < 50; i++) {
            assertEquals(true, set("key" + i, "1"));
        }

        assertEquals(false, set("one more", "1"));
        assertNull(get("one more"));
        assertEquals(true, set("key7", "2"));
        assertEquals("2", get("key7"));
        assertEquals(true, set("key8", null));
        assertEquals(true, set("one more", "1"));
    }

    @Test
    public void onlyJavaScriptRemovesValues() {
        set("a", "1");

        app.module.clearUpdates();
        CodePush.overrideAppVersion("2.0.0");
        app.startAgain();
        CodePush.getJSBundleFile();

        assertEquals("1", get("a"));
    }

    // No name can meet a key that native code reads.
    @Test
    public void aValueDoesNotTouchTheStateOfTheLibrary() {
        Map<String, String> before = new HashMap<>(app.context.fakePreferences.stored);

        set("CODE_PUSH_PENDING_UPDATE", "x");

        Map<String, String> after = new HashMap<>(app.context.fakePreferences.stored);
        after.keySet().removeAll(before.keySet());
        assertEquals(Collections.singleton("CODE_PUSH_LIBRARY_VALUES"), after.keySet());
        assertNull(app.settings.getPendingUpdate());
    }

    @Test
    public void brokenDataDoesNotStopTheStore() {
        app.context.fakePreferences.stored.put("CODE_PUSH_LIBRARY_VALUES", "no json");

        assertNull(get("a"));
        assertEquals(true, set("a", "1"));
        assertEquals("1", get("a"));
    }

    @Test
    public void aDiskErrorIsRefusedAndNotAnError() {
        app.context.fakePreferences.beforeWrite = () -> {
            throw new IllegalStateException("No space left on device");
        };

        assertEquals(false, set("a", "1"));
    }

    private Object set(String key, String value) {
        FakePromise promise = new FakePromise();
        app.module.setLibraryValue(key, value, promise.create());
        assertTrue(promise.isResolved);
        return promise.value;
    }

    private Object get(String key) {
        FakePromise promise = new FakePromise();
        app.module.getLibraryValue(key, promise.create());
        assertTrue(promise.isResolved);
        return promise.value;
    }

    private static String repeat(int times) {
        return String.join("", Collections.nCopies(times, "x"));
    }
}
