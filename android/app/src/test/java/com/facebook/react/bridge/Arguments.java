package com.facebook.react.bridge;

// The class of React Native needs its native library.
public class Arguments {
    public static WritableMap createMap() {
        return new JavaOnlyMap();
    }

    public static WritableArray createArray() {
        return new JavaOnlyArray();
    }
}
