package com.facebook.react;

import com.facebook.react.bridge.JSBundleLoader;
import com.facebook.react.devsupport.interfaces.DevSupportManager;
import com.facebook.react.uimanager.ReactRoot;

import java.util.HashSet;
import java.util.Set;

// The class of React Native needs a running app. This one has the fields that the library sets.
public class ReactInstanceManager {
    public JSBundleLoader mBundleLoader = null;
    public final Set<ReactRoot> mAttachedReactRoots = new HashSet<>();
    public Runnable onRecreate = () -> { };

    public void recreateReactContextInBackground() {
        onRecreate.run();
    }

    public DevSupportManager getDevSupportManager() {
        return null;
    }
}
