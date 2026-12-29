package com.microsoft.codepush.react;

import android.content.Context;
import android.content.res.AssetManager;

import com.facebook.react.bridge.BridgeReactContext;
import com.facebook.react.bridge.LifecycleEventListener;

class FakeReactContext extends BridgeReactContext {
    LifecycleEventListener listener = null;

    FakeReactContext(Context context) {
        super(context);
    }

    @Override
    public AssetManager getAssets() {
        return new AssetManager();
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
