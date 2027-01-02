package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.fail;

import android.content.Context;

import com.facebook.react.ReactPackage;
import com.facebook.react.ReactPackageTurboModuleManagerDelegate;
import com.facebook.react.bridge.JSBundleLoader;
import com.facebook.react.bridge.JavaOnlyMap;
import com.facebook.react.bridge.ReactApplicationContext;
import com.facebook.react.common.JavascriptException;
import com.facebook.react.defaults.DefaultReactHostDelegate;
import com.facebook.react.fabric.ComponentFactory;
import com.facebook.react.fabric.ReactNativeConfig;
import com.facebook.react.internal.featureflags.ReactNativeFeatureFlags;
import com.facebook.react.internal.featureflags.ReactNativeFeatureFlagsLocalAccessor;
import com.facebook.react.runtime.BindingsInstaller;
import com.facebook.react.runtime.JSRuntimeFactory;
import com.facebook.react.runtime.ReactHostDelegate;
import com.facebook.react.runtime.ReactHostImpl;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import kotlin.Unit;
import kotlin.jvm.functions.Function1;

// The option CodePushReportErrors on the New Architecture, for an error while the bundle loads. React Native calls its
// host for it from C++ code that ends the process when Java throws, so no handler for uncaught errors runs. These tests
// use the host, the delegate and the context of React Native itself, and none of them calls a handler of this library.
public class LoadErrorTest {
    private static final String KEY = "CODE_PUSH_UPDATE_ERRORS";

    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private final Thread.UncaughtExceptionHandler handlerOfTheTests = Thread.getDefaultUncaughtExceptionHandler();
    private final List<Exception> errorsOfTheApp = new ArrayList<>();
    // The default of React Native.
    private Function1<Exception, Unit> handlerOfTheDelegate = error -> {
        errorsOfTheApp.add(error);
        throw LoadErrorTest.<RuntimeException>unchecked(error);
    };
    private RunningApp app;
    private ReactHostDelegate delegate;
    private ReactApplicationContext reactContext;

    @Before
    public void startTheApp() throws Exception {
        // React Native without its C++ part, which a unit test does not have.
        set(Class.forName("com.facebook.react.fabric.FabricSoLoader"), null, "didInit", true);
        set(ReactNativeFeatureFlags.class, null, "accessor", new ReactNativeFeatureFlagsLocalAccessor());
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> { });
        app = new RunningApp(files.getRoot());
        app.module.recordStatusReported(JavaOnlyMap.of("appVersion", "1.0.0"));
        app.context.strings.put("CodePushReportErrors", "true");
    }

    @After
    public void stopTheApp() {
        app.stop();
        Thread.setDefaultUncaughtExceptionHandler(handlerOfTheTests);
    }

    @Test
    public void anErrorWhileTheBundleLoadsIsSaved() throws Exception {
        startUpdate("broken");
        JavascriptException error = new JavascriptException("[runtime not ready]: SyntaxError: 1:6:';' expected, stack:\nglobal@1:6\n");

        assertSame(error, failWhileLoading(error));

        assertNotNull("Nothing was saved", stored());
        JSONObject saved = new JSONObject(stored()).getJSONObject("broken");
        assertEquals("SyntaxError", saved.getString("name"));
        assertEquals("1:6:';' expected", saved.getString("message"));
        assertEquals("global@index.android.bundle:1:6", saved.getString("stack"));
        assertEquals(Collections.singletonList(error), errorsOfTheApp);
    }

    @Test
    public void withoutTheOptionReactNativeStaysAsItIs() throws Exception {
        app.context.strings.clear();
        startUpdate("broken");
        JavascriptException error = new JavascriptException("Error: x");

        assertSame(handlerOfTheDelegate, exceptionHandler());
        assertSame(error, failWhileLoading(error));
        assertNull(stored());
    }

    // React Native creates the modules again for each restart, with the same delegate.
    @Test
    public void aRestartDoesNotAddAnotherStep() throws Exception {
        startUpdate("broken");
        Object first = exceptionHandler();
        assertNotSame(handlerOfTheDelegate, first);

        createModules();

        assertSame(first, exceptionHandler());
    }

    // What the restart into an update does.
    @Test
    public void theBundleLoaderOfTheSameDelegateCanStillBeSet() throws Exception {
        startUpdate("good");
        JSBundleLoader loader = JSBundleLoader.createFileLoader("/update/index.android.bundle");

        CodePushNativeModule.findField(delegate.getClass(), "jsBundleLoader", "_jsBundleLoader").set(delegate, loader);

        assertSame(loader, delegate.getJsBundleLoader());
    }

    // An app can have its own handler, which does not throw.
    @Test
    public void anOwnHandlerOfTheAppGetsTheErrorOnce() throws Exception {
        handlerOfTheDelegate = error -> {
            errorsOfTheApp.add(error);
            return Unit.INSTANCE;
        };
        startUpdate("broken");
        JavascriptException error = new JavascriptException("Error: x");

        reactContext.handleException(error);

        assertEquals(Collections.singletonList(error), errorsOfTheApp);
        assertNotNull(stored());
    }

    @Test
    public void anotherErrorIsHandedOnAndNotSaved() throws Exception {
        startUpdate("broken");
        // Checked, so a wrapper around it would show.
        IOException error = new IOException("no memory");

        assertSame(error, failWhileLoading(error));
        assertNull(stored());
    }

    @Test
    public void anUpdateThatIsReadyHasNoError() throws Exception {
        startUpdate("good");
        app.module.notifyApplicationReady(new FakePromise().create());

        failWhileLoading(new JavascriptException("Error: late"));

        assertNull(stored());
    }

    @Test
    public void aFullDiskDoesNotHideTheErrorOfTheApp() throws Exception {
        startUpdate("broken");
        app.context.fakePreferences.beforeWrite = () -> {
            throw new IllegalStateException("No space left on device");
        };
        JavascriptException error = new JavascriptException("Error: x");

        assertSame(error, failWhileLoading(error));
    }

    // Expo has its own delegate, and a later React Native can have other fields.
    @Test
    public void anUnknownDelegateIsNotTouched() throws Exception {
        List<String> calls = new ArrayList<>();
        delegate = (ReactHostDelegate) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{ReactHostDelegate.class},
                (proxy, method, arguments) -> {
                    calls.add(method.getName());
                    return method.getReturnType() == String.class ? "index" : null;
                });
        startUpdate("broken");
        calls.clear();

        reactContext.handleException(new JavascriptException("Error: x"));

        assertEquals(Collections.singletonList("handleInstanceException"), calls);
        assertNull(stored());
    }

    // An app can write its own. Its field can have the same name and take something else.
    @Test
    public void aDelegateOfTheAppIsNotTouched() throws Exception {
        OwnDelegate own = new OwnDelegate();
        delegate = own;
        startUpdate("broken");

        reactContext.handleException(new JavascriptException("Error: x"));

        assertEquals(Collections.singletonList("Error: x"), own.messages);
        assertNull(stored());
    }

    private static class OwnDelegate implements ReactHostDelegate {
        final List<String> messages = new ArrayList<>();
        private final Function1<String, Unit> exceptionHandler = message -> {
            messages.add(message);
            return Unit.INSTANCE;
        };

        public void handleInstanceException(Exception error) {
            exceptionHandler.invoke(error.getMessage());
        }

        // Only in older versions of React Native.
        public ReactNativeConfig getReactNativeConfig() { return null; }
        public String getJsMainModulePath() { return "index"; }
        public BindingsInstaller getBindingsInstaller() { return null; }
        public List<ReactPackage> getReactPackages() { return null; }
        public JSRuntimeFactory getJsRuntimeFactory() { return null; }
        public JSBundleLoader getJsBundleLoader() { return null; }
        public ReactPackageTurboModuleManagerDelegate.Builder getTurboModuleManagerDelegateBuilder() { return null; }
    }

    // The old architecture, or a context without a host.
    @Test
    public void aContextWithoutAHostIsNotTouched() {
        app.startAgain();
        FakeReactContext other = new FakeReactContext(app.context);
        assertEquals(2, app.codePush.createNativeModules(other).size());
        other.isBridgeless = true;
        assertEquals(2, app.codePush.createNativeModules(other).size());
        assertFalse(app.context.fakePreferences.stored.containsKey(KEY));
    }

    private void startUpdate(String hash) throws Exception {
        app.startAgain();
        app.download(hash);
        app.install(hash, CodePushInstallMode.ON_NEXT_RESTART, 0);
        app.startAgain();
        CodePush.getJSBundleFile();

        if (delegate == null) {
            delegate = withoutConstructor(DefaultReactHostDelegate.class);
            set(DefaultReactHostDelegate.class, delegate, "jsMainModulePath", "index");
            set(DefaultReactHostDelegate.class, delegate, "exceptionHandler", handlerOfTheDelegate);
        }
        ReactHostImpl host = new ReactHostImpl(app.context, delegate, withoutConstructor(ComponentFactory.class),
                Runnable::run, Runnable::run, false, false, null);
        // The class is not public in older versions of React Native.
        Constructor<?> constructor = Class.forName("com.facebook.react.runtime.BridgelessReactContext")
                .getDeclaredConstructor(Context.class, ReactHostImpl.class);
        constructor.setAccessible(true);
        reactContext = (ReactApplicationContext) constructor.newInstance(app.context, host);
        createModules();
    }

    // React Native calls this before it loads the bundle.
    private void createModules() {
        assertEquals(2, app.codePush.createNativeModules(reactContext).size());
    }

    // Through ReactHostImpl, as React Native does when the bundle does not run.
    private Throwable failWhileLoading(Exception error) {
        try {
            reactContext.handleException(error);
        } catch (Throwable thrown) {
            return thrown;
        }
        fail("React Native did not end the app");
        return null;
    }

    private String stored() {
        return app.context.fakePreferences.stored.get(KEY);
    }

    private Object exceptionHandler() throws Exception {
        return CodePushNativeModule.findField(DefaultReactHostDelegate.class, "exceptionHandler", "exceptionHandler").get(delegate);
    }

    private static void set(Class<?> type, Object owner, String name, Object value) throws Exception {
        CodePushNativeModule.findField(type, name, name).set(owner, value);
    }

    @SuppressWarnings("unchecked")
    private static <E extends Exception> E unchecked(Exception error) throws E {
        throw (E) error;
    }

    // Their constructors need the C++ part of React Native.
    @SuppressWarnings("unchecked")
    private static <T> T withoutConstructor(Class<T> type) throws Exception {
        Field unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        unsafe.setAccessible(true);
        return (T) unsafe.getType().getMethod("allocateInstance", Class.class).invoke(unsafe.get(null), type);
    }
}
