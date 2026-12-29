package com.microsoft.codepush.react;

import android.content.Context;
import android.content.res.AssetManager;

import com.facebook.react.bridge.BridgeReactContext;
import com.facebook.react.bridge.JavaScriptModule;
import com.facebook.react.bridge.LifecycleEventListener;
import com.facebook.react.modules.core.DeviceEventManagerModule;

import java.util.ArrayList;
import java.util.List;

class FakeReactContext extends BridgeReactContext {
    LifecycleEventListener listener = null;
    boolean isBridgeless = false;
    final List<Object> events = new ArrayList<>();

    FakeReactContext(Context context) {
        super(context);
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
    public void addLifecycleEventListener(LifecycleEventListener added) {
        listener = added;
    }

    @Override
    public void removeLifecycleEventListener(LifecycleEventListener removed) {
        listener = null;
    }
}
