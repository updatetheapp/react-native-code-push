package com.microsoft.codepush.react;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

import com.facebook.react.MemoryPressureRouter;
import com.facebook.react.ReactHost;
import com.facebook.react.ReactInstanceEventListener;
import com.facebook.react.bridge.JSBundleLoader;
import com.facebook.react.bridge.ReactContext;
import com.facebook.react.bridge.queue.ReactQueueConfiguration;
import com.facebook.react.common.LifecycleState;
import com.facebook.react.devsupport.interfaces.DevSupportManager;
import com.facebook.react.interfaces.TaskInterface;
import com.facebook.react.interfaces.fabric.ReactSurface;
import com.facebook.react.modules.core.DefaultHardwareBackBtnHandler;

import kotlin.Unit;
import kotlin.jvm.functions.Function0;
import kotlin.jvm.functions.Function1;

// The New Architecture. Only the reload does something.
class FakeReactHost implements ReactHost {
    static class Delegate {
        JSBundleLoader jsBundleLoader = null;
    }

    Object reactHostDelegate = new Delegate();
    Runnable onReload = () -> { };

    public TaskInterface<Void> reload(String reason) {
        onReload.run();
        return null;
    }

    public LifecycleState getLifecycleState() { return null; }
    public ReactContext getCurrentReactContext() { return null; }
    public DevSupportManager getDevSupportManager() { return null; }
    public ReactQueueConfiguration getReactQueueConfiguration() { return null; }
    public MemoryPressureRouter getMemoryPressureRouter() { return null; }
    public boolean onBackPressed() { return false; }
    public void onHostResume(Activity activity, DefaultHardwareBackBtnHandler handler) { }
    public void onHostResume(Activity activity) { }
    public void onHostLeaveHint(Activity activity) { }
    public void onHostPause(Activity activity) { }
    public void onHostPause() { }
    public void onHostDestroy() { }
    public void onHostDestroy(Activity activity) { }
    public ReactSurface createSurface(Context context, String name, Bundle properties) { return null; }
    public TaskInterface<Void> start() { return null; }
    public TaskInterface<Void> destroy(String reason, Exception e) { return null; }
    public TaskInterface<Void> destroy(String reason, Exception e, Function1<? super Boolean, Unit> done) { return null; }
    public void invalidate() { }
    public void onActivityResult(Activity activity, int request, int result, Intent data) { }
    public void onWindowFocusChange(boolean hasFocus) { }
    public void onNewIntent(Intent intent) { }
    public void onConfigurationChanged(Context context) { }
    public void addBeforeDestroyListener(Function0<Unit> listener) { }
    public void removeBeforeDestroyListener(Function0<Unit> listener) { }
    public void addReactInstanceEventListener(ReactInstanceEventListener listener) { }
    public void removeReactInstanceEventListener(ReactInstanceEventListener listener) { }
}
