package com.microsoft.codepush.react;

import com.facebook.react.bridge.Promise;

import java.lang.reflect.Proxy;

// Remembers how the promise ended.
class FakePromise {
    boolean isResolved = false;
    Throwable error = null;

    Promise create() {
        return (Promise) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Promise.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("resolve")) {
                        isResolved = true;
                    } else {
                        error = (Throwable) args[0];
                    }
                    return null;
                });
    }
}
