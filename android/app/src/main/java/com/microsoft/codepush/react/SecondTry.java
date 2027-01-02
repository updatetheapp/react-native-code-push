package com.microsoft.codepush.react;

import com.facebook.react.bridge.Arguments;
import com.facebook.react.bridge.Promise;
import com.facebook.react.bridge.ReactContext;
import com.facebook.react.bridge.ReadableArray;
import com.facebook.react.bridge.WritableMap;
import com.facebook.react.modules.network.CustomClientBuilder;
import com.facebook.react.modules.network.NetworkingModule;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.ConnectionPool;
import okhttp3.Headers;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * The second try of an update check, on a connection of its own. A second fetch cannot do this: over HTTP/2 it uses the
 * dead connection of the first one again, and it waits without a limit for the same dead address of the server.
 *
 * The client is that of fetch, with the certificates, interceptors, proxy and cookies of the app. React Native has no
 * method for it, so it is read from its module. If that is not possible, nothing is sent, and JavaScript uses fetch.
 * There is never a client without the settings of the app, because it would go around its certificate pinning.
 */
class SecondTry {
    // Android repeats the first packet after 1 and 3 seconds. Two dead addresses leave time for a third one.
    private static final int CONNECT_LIMIT_MILLIS = 4000;
    // JavaScript gives the second try 15 seconds.
    private static final int CALL_LIMIT_MILLIS = 14000;

    private final ReactContext mReactContext;
    private final Map<Integer, Call> mCalls = new ConcurrentHashMap<>();

    SecondTry(ReactContext reactContext) {
        mReactContext = reactContext;
    }

    /** Resolves to null when nothing was sent. headers: pairs of a name and a value. */
    void send(final int id, String url, ReadableArray headers, final Promise promise) {
        final ConnectionPool connections;
        Call call;
        try {
            NetworkingModule networkingModule = mReactContext.getNativeModule(NetworkingModule.class);
            if (networkingModule == null) {
                throw new IllegalStateException("there is no NetworkingModule");
            }
            OkHttpClient client = createClient(networkingModule);
            connections = client.connectionPool();
            call = client.newCall(createRequest(networkingModule, url, headers));
        } catch (Exception | LinkageError e) {
            CodePushUtils.log("The second try of the update check uses fetch: " + e);
            promise.resolve(null);
            return;
        }

        mCalls.put(id, call);
        call.enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                end();
                promise.reject(e);
            }

            @Override
            public void onResponse(Call call, Response response) {
                try (ResponseBody body = response.body()) {
                    WritableMap answer = Arguments.createMap();
                    answer.putInt("statusCode", response.code());
                    // Always UTF-8, as fetch reads it.
                    answer.putString("body", new String(body.bytes(), StandardCharsets.UTF_8));
                    promise.resolve(answer);
                } catch (IOException e) {
                    promise.reject(e);
                } finally {
                    end();
                }
            }

            private void end() {
                mCalls.remove(id);
                connections.evictAll();
            }
        });
    }

    void cancel(int id) {
        Call call = mCalls.remove(id);
        if (call != null) {
            call.cancel();
        }
    }

    void cancelAll() {
        for (Integer id : mCalls.keySet()) {
            cancel(id);
        }
    }

    private static OkHttpClient createClient(NetworkingModule networkingModule) throws ReflectiveOperationException {
        OkHttpClient client = (OkHttpClient) getOnlyField(NetworkingModule.class, OkHttpClient.class).get(networkingModule);
        CustomClientBuilder settings = (CustomClientBuilder) getOnlyField(NetworkingModule.class, CustomClientBuilder.class).get(networkingModule);

        OkHttpClient.Builder builder = client.newBuilder();
        if (settings != null) {
            settings.apply(builder);
        }
        return builder
                // Not 0 connections: OkHttp then closes one after the last byte, before the end of its HTTP/2 stream,
                // and a good answer becomes an error.
                .connectionPool(new ConnectionPool(1, 1, TimeUnit.SECONDS))
                .connectTimeout(CONNECT_LIMIT_MILLIS, TimeUnit.MILLISECONDS)
                .callTimeout(CALL_LIMIT_MILLIS, TimeUnit.MILLISECONDS)
                .build();
    }

    private static Request createRequest(NetworkingModule networkingModule, String url, ReadableArray headers) throws ReflectiveOperationException {
        Headers.Builder builder = new Headers.Builder();
        for (int i = 0; i < headers.size(); i++) {
            ReadableArray header = headers.getArray(i);
            builder.add(header.getString(0), header.getString(1));
        }
        // The module adds it to each request that has none.
        String userAgent = (String) getOnlyField(NetworkingModule.class, String.class).get(networkingModule);
        if (userAgent != null && builder.get("User-Agent") == null) {
            builder.add("User-Agent", userAgent);
        }
        return new Request.Builder().url(url).headers(builder.build()).build();
    }

    // By the type, because the names are not the same in each version of React Native. Constants do not count.
    static Field getOnlyField(Class<?> owner, Class<?> type) throws NoSuchFieldException {
        Field onlyField = null;
        for (Field field : owner.getDeclaredFields()) {
            boolean isConstant = Modifier.isStatic(field.getModifiers()) && Modifier.isFinal(field.getModifiers());
            if (field.getType() != type || isConstant) {
                continue;
            }
            if (onlyField != null) {
                throw new NoSuchFieldException(owner.getSimpleName() + " has more than one field of type " + type.getName());
            }
            onlyField = field;
        }
        if (onlyField == null) {
            throw new NoSuchFieldException(owner.getSimpleName() + " has no field of type " + type.getName());
        }
        onlyField.setAccessible(true);
        return onlyField;
    }
}
