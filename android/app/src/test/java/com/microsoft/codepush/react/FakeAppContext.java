package com.microsoft.codepush.react;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Resources;

import java.io.File;

// An app with its own files and preferences.
class FakeAppContext extends Application {
    private final File filesDir;
    private final SharedPreferences preferences = new FakePreferences().create();

    String buildTime = "1";

    FakeAppContext(File filesDir) {
        this.filesDir = filesDir;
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
            public String getString(int id) {
                if (buildTime == null) {
                    throw new NotFoundException();
                }
                return buildTime;
            }
        };
    }
}
