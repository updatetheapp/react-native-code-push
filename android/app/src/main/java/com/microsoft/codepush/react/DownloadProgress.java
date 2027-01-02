package com.microsoft.codepush.react;

import com.facebook.react.bridge.Arguments;
import com.facebook.react.bridge.WritableMap;

class DownloadProgress {
    private long mTotalBytes;
    private long mReceivedBytes;
    private boolean mIsOfPatch;

    public DownloadProgress(long totalBytes, long receivedBytes, boolean isOfPatch) {
        mTotalBytes = totalBytes;
        mReceivedBytes = receivedBytes;
        mIsOfPatch = isOfPatch;
    }

    public WritableMap createWritableMap() {
        WritableMap map = Arguments.createMap();
        if (mTotalBytes < Integer.MAX_VALUE) {
            map.putInt("totalBytes", (int) mTotalBytes);
            map.putInt("receivedBytes", (int) mReceivedBytes);
        } else {
            map.putDouble("totalBytes", mTotalBytes);
            map.putDouble("receivedBytes", mReceivedBytes);
        }
        return map;
    }

    public long getReceivedBytes() {
        return mReceivedBytes;
    }

    public boolean isOfPatch() {
        return mIsOfPatch;
    }

    public boolean isCompleted() {
        return mTotalBytes == mReceivedBytes;
    }
}
