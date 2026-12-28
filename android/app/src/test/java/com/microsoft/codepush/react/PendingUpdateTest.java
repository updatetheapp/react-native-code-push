package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;

public class PendingUpdateTest {
    private final Map<String, String> stored = new HashMap<>();
    private SettingsManager settings;

    @Before
    public void setUp() {
        settings = new SettingsManager(contextWithPreferences());
    }

    @Test
    public void retriesAnInterruptedStartOnlyOnce() {
        settings.savePendingUpdate("hash", true);

        settings.setLoadingUpdateInterrupted(true);
        assertTrue(settings.retryInterruptedUpdate());

        settings.setLoadingUpdateInterrupted(true);
        assertFalse(settings.retryInterruptedUpdate());
    }

    @Test
    public void doesNotRetryAfterACrash() {
        settings.savePendingUpdate("hash", true);

        assertFalse(settings.retryInterruptedUpdate());
    }

    @Test
    public void doesNotRetryAfterACrashDuringTheRetry() {
        settings.savePendingUpdate("hash", true);
        settings.setLoadingUpdateInterrupted(true);
        settings.retryInterruptedUpdate();

        assertFalse(settings.retryInterruptedUpdate());
    }

    @Test
    public void doesNotRetryWhenTheUserCameBackBeforeTheCrash() {
        settings.savePendingUpdate("hash", true);
        settings.setLoadingUpdateInterrupted(true);
        settings.setLoadingUpdateInterrupted(false);

        assertFalse(settings.retryInterruptedUpdate());
    }

    @Test
    public void keepsTheRecordOfAnUpdateThatIsNotLoading() {
        settings.savePendingUpdate("hash", false);
        String before = stored.get(CodePushConstants.PENDING_UPDATE_KEY);

        settings.setLoadingUpdateInterrupted(true);

        assertEquals(before, stored.get(CodePushConstants.PENDING_UPDATE_KEY));
        assertTrue(settings.isPendingUpdate("hash"));
    }

    @Test
    public void givesTheNextUpdateItsOwnRetry() {
        settings.savePendingUpdate("first", true);
        settings.setLoadingUpdateInterrupted(true);
        settings.retryInterruptedUpdate();

        settings.savePendingUpdate("second", true);
        settings.setLoadingUpdateInterrupted(true);

        assertTrue(settings.retryInterruptedUpdate());
    }

    @Test
    public void readsTheDataOfVersion901() {
        stored.put(CodePushConstants.PENDING_UPDATE_KEY, "{\"hash\":\"new\",\"isLoading\":false}");
        stored.put(CodePushConstants.FAILED_UPDATES_KEY, "[{\"packageHash\":\"broken\"}]");

        assertTrue(settings.isPendingUpdate("new"));
        assertTrue(settings.isFailedHash("broken"));
        assertFalse(settings.retryInterruptedUpdate());
    }

    private Context contextWithPreferences() {
        return new ContextWrapper(null) {
            @Override
            public SharedPreferences getSharedPreferences(String name, int mode) {
                return preferences();
            }
        };
    }

    private SharedPreferences preferences() {
        SharedPreferences.Editor editor = editor();
        return (SharedPreferences) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("edit")) {
                        return editor;
                    }
                    return stored.getOrDefault((String) args[0], (String) args[1]);
                });
    }

    private SharedPreferences.Editor editor() {
        return (SharedPreferences.Editor) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{SharedPreferences.Editor.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "putString":
                            stored.put((String) args[0], (String) args[1]);
                            return proxy;
                        case "remove":
                            stored.remove((String) args[0]);
                            return proxy;
                        case "commit":
                            return true;
                        default:
                            throw new UnsupportedOperationException(method.getName());
                    }
                });
    }
}
