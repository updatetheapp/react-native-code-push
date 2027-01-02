package com.microsoft.codepush.react;

import com.facebook.react.bridge.Promise;

import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

// Remembers how the promise ended.
class FakePromise {
    boolean isResolved = false;
    Object value = null;
    Throwable error = null;
    private final CountDownLatch end = new CountDownLatch(1);

    boolean endsWithin(int seconds) throws InterruptedException {
        return end.await(seconds, TimeUnit.SECONDS);
    }

    Promise create() {
        return (Promise) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Promise.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("resolve")) {
                        isResolved = true;
                        value = args[0];
                    } else {
                        error = (Throwable) args[0];
                    }
                    end.countDown();
                    return null;
                });
    }
}
