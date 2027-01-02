package com.microsoft.codepush.react;

// The thread of the download and the UI thread both send events of one download. The numbers only go up.
// After a failed patch they start again once, with the total of the full update.
class DownloadProgressEventDispatcher {
    private final DownloadProgressCallback mEmitter;
    private long mLastReceivedBytes = -1;
    private boolean mIsLastOfPatch = false;

    DownloadProgressEventDispatcher(DownloadProgressCallback emitter) {
        mEmitter = emitter;
    }

    synchronized void dispatch(DownloadProgress downloadProgress) {
        boolean isStartOfFullUpdate = mIsLastOfPatch && !downloadProgress.isOfPatch();
        boolean isLate = mLastReceivedBytes >= 0 && !mIsLastOfPatch && downloadProgress.isOfPatch();
        if (isLate || (!isStartOfFullUpdate && downloadProgress.getReceivedBytes() <= mLastReceivedBytes)) {
            return;
        }
        mIsLastOfPatch = downloadProgress.isOfPatch();
        mLastReceivedBytes = downloadProgress.getReceivedBytes();
        mEmitter.call(downloadProgress);
    }
}
