package com.microsoft.codepush.react;

// The thread of the download and the UI thread both send events of one download. The numbers only go up.
class DownloadProgressEventDispatcher {
    private final DownloadProgressCallback mEmitter;
    private long mLastReceivedBytes = -1;

    DownloadProgressEventDispatcher(DownloadProgressCallback emitter) {
        mEmitter = emitter;
    }

    synchronized void dispatch(DownloadProgress downloadProgress) {
        if (downloadProgress.getReceivedBytes() <= mLastReceivedBytes) {
            return;
        }
        mLastReceivedBytes = downloadProgress.getReceivedBytes();
        mEmitter.call(downloadProgress);
    }
}
