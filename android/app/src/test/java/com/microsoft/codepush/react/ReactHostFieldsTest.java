package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.facebook.react.bridge.JSBundleLoader;
import com.facebook.react.defaults.DefaultReactHostDelegate;
import com.facebook.react.runtime.ReactHostDelegate;
import com.facebook.react.runtime.ReactHostImpl;

import org.junit.Test;

import java.util.Arrays;

// CodePushNativeModule.setJSBundle sets a private field of React Native. This test fails when a new
// React Native version renames it.
public class ReactHostFieldsTest {
    @Test
    public void reactHostHasTheDelegateField() {
        assertTrue(Arrays.stream(ReactHostImpl.class.getDeclaredFields()).anyMatch(field ->
                (field.getName().equals("reactHostDelegate") || field.getName().equals("mReactHostDelegate"))
                        && field.getType() == ReactHostDelegate.class));
    }

    @Test
    public void defaultDelegateHasTheBundleLoaderField() throws NoSuchFieldException {
        assertEquals(JSBundleLoader.class, DefaultReactHostDelegate.class.getDeclaredField("jsBundleLoader").getType());
    }

    @Test
    public void findsTheBundleLoaderFieldOfTheExpoDelegate() throws NoSuchFieldException {
        assertEquals("_jsBundleLoader",
                CodePushNativeModule.findField(ExpoDelegate.class, "jsBundleLoader", "_jsBundleLoader").getName());
    }

    // The same field as expo.modules.ExpoReactHostFactory.ExpoReactHostDelegate, where jsBundleLoader is only a getter.
    private static class ExpoDelegate {
        private JSBundleLoader _jsBundleLoader;
    }
}
