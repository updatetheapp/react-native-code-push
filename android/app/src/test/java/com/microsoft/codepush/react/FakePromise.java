package com.microsoft.codepush.react;

import com.facebook.react.bridge.Promise;

import java.lang.reflect.Proxy;

// Remembers how the promise ended.
class FakePromise {
    boolean isResolved = false;
    Object value = null;
    Throwable error = null;

    Promise create() {
        return (Promise) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Promise.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("resolve")) {
                        isResolved = true;
                        value = args[0];
                    } else {
                        error = (Throwable) args[0];
                    }
                    return null;
                });
    }
}
