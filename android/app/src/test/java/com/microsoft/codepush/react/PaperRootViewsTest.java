package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;

import android.view.View;
import android.view.ViewGroup;

import com.facebook.react.uimanager.ReactRoot;
import com.facebook.react.uimanager.common.UIManagerType;

import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.Set;

public class PaperRootViewsTest {
    // The field of ReactInstanceManager.
    private static class InstanceManager {
        private final Set<ReactRoot> mAttachedReactRoots = new HashSet<>();
    }

    static class RootView extends ViewGroup {
        int id = 1;
        int removals = 0;

        RootView() {
            super(null);
        }

        @Override
        protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        }

        @Override
        public void removeAllViews() {
            removals++;
        }

        @Override
        public void setId(int newId) {
            id = newId;
        }
    }

    private final InstanceManager instanceManager = new InstanceManager();

    @Test
    public void clearsARootOfTheOldArchitecture() {
        RootView view = attach(UIManagerType.LEGACY);

        PaperRootViews.clear(instanceManager);

        assertEquals(1, view.removals);
        assertEquals(View.NO_ID, view.id);
    }

    @Test
    public void keepsARootOfTheNewArchitecture() {
        RootView view = attach(UIManagerType.FABRIC);

        PaperRootViews.clear(instanceManager);

        assertEquals(0, view.removals);
        assertEquals(1, view.id);
    }

    @Test
    public void aReactNativeWithoutTheFieldDoesNotStopTheRestart() {
        PaperRootViews.clear(new Object());
    }

    private RootView attach(int type) {
        RootView view = new RootView();
        instanceManager.mAttachedReactRoots.add(root(type, view));
        return view;
    }

    static ReactRoot root(int type, RootView view) {
        return (ReactRoot) Proxy.newProxyInstance(PaperRootViewsTest.class.getClassLoader(),
                new Class<?>[]{ReactRoot.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getUIManagerType": return type;
                        case "getRootViewGroup": return view;
                        case "hashCode": return System.identityHashCode(proxy);
                        case "equals": return proxy == args[0];
                        default: return null;
                    }
                });
    }
}
