package com.microsoft.codepush.react;

import android.content.Context;
import android.content.res.AssetManager;

import com.facebook.react.bridge.BridgeReactContext;
import com.facebook.react.bridge.JavaScriptModule;
import com.facebook.react.bridge.LifecycleEventListener;
import com.facebook.react.bridge.NativeModule;
import com.facebook.react.common.LifecycleState;
import com.facebook.react.modules.core.DeviceEventManagerModule;

import java.util.ArrayList;
import java.util.List;

class FakeReactContext extends BridgeReactContext {
    LifecycleEventListener listener = null;
    boolean isBridgeless = false;
    // The modules that the library asked for.
    final List<Class<?>> askedModules = new ArrayList<>();
    NativeModule networkingModule = null;
    private final LifecycleState state;
    final List<Object> events = new ArrayList<>();

    FakeReactContext(Context context) {
        this(context, LifecycleState.RESUMED);
    }

    FakeReactContext(Context context, LifecycleState state) {
        super(context);
        this.state = state;
    }

    @Override
    public LifecycleState getLifecycleState() {
        return state;
    }

    @Override
    public boolean isBridgeless() {
        return isBridgeless;
    }

    @Override
    public AssetManager getAssets() {
        return new AssetManager();
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T extends JavaScriptModule> T getJSModule(Class<T> type) {
        return (T) (DeviceEventManagerModule.RCTDeviceEventEmitter) (name, data) -> events.add(data);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T extends NativeModule> T getNativeModule(Class<T> type) {
        askedModules.add(type);
        return (T) networkingModule;
    }

    @Override
    public void addLifecycleEventListener(LifecycleEventListener added) {
        listener = added;
    }

    @Override
    public void removeLifecycleEventListener(LifecycleEventListener removed) {
        listener = null;
    }
}
