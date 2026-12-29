package com.microsoft.codepush.react;

import android.content.Context;
import android.content.res.AssetManager;

import com.facebook.react.bridge.BridgeReactContext;

class FakeReactContext extends BridgeReactContext {
    FakeReactContext(Context context) {
        super(context);
    }

    @Override
    public AssetManager getAssets() {
        return new AssetManager();
    }
}
