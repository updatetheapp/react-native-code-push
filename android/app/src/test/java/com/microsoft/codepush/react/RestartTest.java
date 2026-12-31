package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.os.Handler;

import com.facebook.react.ReactInstanceManager;
import com.facebook.react.bridge.JSBundleLoader;
import com.facebook.react.bridge.JSBundleLoaderDelegate;
import com.facebook.react.uimanager.common.UIManagerType;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

// restartApp() with a waiting update, up to the call that reloads React Native, on both architectures.
public class RestartTest {
    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private final List<String> restartedWith = new ArrayList<>();
    private final FakeReactHost host = new FakeReactHost();
    private ReactInstanceManager instanceManager = new ReactInstanceManager();
    private RunningApp app;

    @Before
    public void installAnUpdate() throws IOException {
        Handler.posts.clear();
        host.onReload = () -> restartedWith.add(bundleFile(((FakeReactHost.Delegate) host.reactHostDelegate).jsBundleLoader));
        instanceManager.onRecreate = () -> restartedWith.add(bundleFile(instanceManager.mBundleLoader));

        app = new RunningApp(files.getRoot());
        app.context.reactHost = host;
        CodePush.setReactInstanceHolder(() -> instanceManager);
        CodePush.getJSBundleFile();
        app.download("new");
        app.install("new", CodePushInstallMode.ON_NEXT_RESTART, 0);
    }

    @After
    public void stopTheApp() {
        CodePush.setReactInstanceHolder(null);
        app.stop();
    }

    @Test
    public void theNewArchitectureLoadsTheUpdate() {
        restart(true);

        assertTheUpdateStarted();
    }

    @Test
    public void theOldArchitectureLoadsTheUpdate() {
        restart(false);

        assertTheUpdateStarted();
    }

    @Test
    public void theNewArchitectureWithoutTheLoaderFieldKeepsTheUpdateWaiting() {
        host.reactHostDelegate = new Object();

        restart(true);

        assertTheUpdateWaits();
    }

    // No activity, so the way around over a new activity does not work either.
    @Test
    public void theOldArchitectureWithoutTheLoaderFieldKeepsTheUpdateWaiting() {
        // The field is private to its class, so a subclass does not have it.
        instanceManager = new ReactInstanceManager() { };

        restart(false);

        assertTheUpdateWaits();
    }

    @Test
    public void theOldArchitectureRemovesTheOldViews() {
        PaperRootViewsTest.RootView view = new PaperRootViewsTest.RootView();
        instanceManager.mAttachedReactRoots.add(PaperRootViewsTest.root(UIManagerType.LEGACY, view));

        restart(false);

        assertEquals(1, view.removals);
    }

    private void restart(boolean isBridgeless) {
        app.reactContext.isBridgeless = isBridgeless;
        app.module.restartApp(true, new FakePromise().create());
        Handler.runMainThread();
    }

    private void assertTheUpdateStarted() {
        assertEquals(Collections.singletonList(new File(files.getRoot(), "CodePush/new/index.android.bundle").getPath()),
                restartedWith);
        assertFalse(app.settings.isPendingUpdate(null));
        assertTrue(app.codePush.didUpdate());
    }

    // The old bundle goes on. When it confirms, the update still waits and only gets the mark.
    private void assertTheUpdateWaits() {
        app.module.notifyApplicationReady(new FakePromise().create());

        assertEquals(Collections.emptyList(), restartedWith);
        assertTrue(app.settings.isPendingUpdate("new"));
        assertTrue(app.settings.isConfirmedBeforeLoading());
        assertFalse(app.codePush.didUpdate());
    }

    private static String bundleFile(JSBundleLoader loader) {
        List<String> names = new ArrayList<>();
        loader.loadScript((JSBundleLoaderDelegate) Proxy.newProxyInstance(RestartTest.class.getClassLoader(),
                new Class<?>[]{JSBundleLoaderDelegate.class}, (proxy, method, args) -> {
                    names.add((String) args[0]);
                    return null;
                }));
        return names.get(0);
    }
}
