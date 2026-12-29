package com.microsoft.codepush.react;

import android.content.SharedPreferences;

import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

// SharedPreferences in memory, with the string methods that SettingsManager uses.
class FakePreferences {
    final Map<String, String> stored = new ConcurrentHashMap<>();

    SharedPreferences create() {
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
                        case "apply":
                            return null;
                        case "commit":
                            return true;
                        default:
                            throw new UnsupportedOperationException(method.getName());
                    }
                });
    }
}
