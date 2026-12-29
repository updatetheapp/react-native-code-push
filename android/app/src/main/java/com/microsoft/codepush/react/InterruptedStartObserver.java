package com.microsoft.codepush.react;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;

// Tells a start of an update that the user interrupted from a crash of the update.
class InterruptedStartObserver implements Application.ActivityLifecycleCallbacks {
    private final SettingsManager mSettingsManager;
    private volatile boolean mIsOnScreen = false;

    InterruptedStartObserver(SettingsManager settingsManager) {
        mSettingsManager = settingsManager;
    }

    boolean isOnScreen() {
        return mIsOnScreen;
    }

    @Override
    public void onActivityPaused(Activity activity) {
        mIsOnScreen = false;
        // For an update that was installed while the activity was already on the screen.
        mSettingsManager.setLoadingUpdateHadScreen();
        // After a crash Android also pauses the activity, but finishes it, while the process still ends.
        if (!activity.isFinishing()) {
            mSettingsManager.setLoadingUpdateInterrupted(true);
        }
    }

    @Override
    public void onActivityResumed(Activity activity) {
        mIsOnScreen = true;
        // Not only in onActivityCreated: the template creates this observer after that event.
        mSettingsManager.setLoadingUpdateHadScreen();
        mSettingsManager.setLoadingUpdateInterrupted(false);
    }

    @Override
    public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
        // As early as possible, because a crash before this looks like a start without a screen.
        mSettingsManager.setLoadingUpdateHadScreen();
    }

    @Override
    public void onActivityStarted(Activity activity) {
        mSettingsManager.setLoadingUpdateHadScreen();
    }

    @Override
    public void onActivityStopped(Activity activity) {
    }

    @Override
    public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
    }

    @Override
    public void onActivityDestroyed(Activity activity) {
    }
}
