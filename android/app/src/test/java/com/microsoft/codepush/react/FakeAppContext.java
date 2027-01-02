package com.microsoft.codepush.react;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import android.content.res.Resources;

import com.facebook.react.ReactApplication;
import com.facebook.react.ReactHost;
import com.facebook.react.ReactNativeHost;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

// An app with its own files and preferences.
class FakeAppContext extends Application implements ReactApplication {
    private final File filesDir;
    final FakePreferences fakePreferences = new FakePreferences();
    private final SharedPreferences preferences = fakePreferences.create();

    String buildTime = "1";
    ReactHost reactHost = null;
    // The string resources of the app, besides the build time.
    final Map<String, String> strings = new LinkedHashMap<>();
    // The strings that the library looked for.
    final Set<String> askedStrings = new HashSet<>();

    FakeAppContext(File filesDir) {
        this.filesDir = filesDir;
    }

    @Override
    public ReactHost getReactHost() {
        return reactHost;
    }

    @Override
    public ReactNativeHost getReactNativeHost() {
        return null;
    }

    // Of the last process. Null until the library starts.
    ActivityLifecycleCallbacks activityEvents = null;

    @Override
    public void registerActivityLifecycleCallbacks(ActivityLifecycleCallbacks callbacks) {
        activityEvents = callbacks;
    }

    @Override
    public Context getApplicationContext() {
        return this;
    }

    @Override
    public AssetManager getAssets() {
        return new AssetManager();
    }

    @Override
    public File getFilesDir() {
        return filesDir;
    }

    @Override
    public String getPackageName() {
        return "app";
    }

    @Override
    public SharedPreferences getSharedPreferences(String name, int mode) {
        return preferences;
    }

    @Override
    public Resources getResources() {
        return new Resources(null, null, null) {
            @Override
            public int getIdentifier(String name, String type, String packageName) {
                askedStrings.add(name);
                return new ArrayList<>(strings.keySet()).indexOf(name) + 1;
            }

            @Override
            public String getString(int id) {
                if (id > 0) {
                    return new ArrayList<>(strings.values()).get(id - 1);
                }
                if (buildTime == null) {
                    throw new NotFoundException();
                }
                return buildTime;
            }
        };
    }
}
