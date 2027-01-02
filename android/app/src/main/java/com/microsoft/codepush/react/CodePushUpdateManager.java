package com.microsoft.codepush.react;

import android.os.Build;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.Timer;
import java.util.TimerTask;
import java.util.UUID;
import java.util.zip.ZipException;

import javax.net.ssl.HttpsURLConnection;

public class CodePushUpdateManager {

    // Held while the record of the pending update and the current package do not fit together.
    static final Object sInstallLock = new Object();

    // Held while the folder of an update is replaced or all are deleted, so that nobody uses it in between.
    private static final Object sReplaceLock = new Object();

    // A running download writes all the time and breaks after one minute without data. So nobody uses a working
    // folder without a write for this long.
    private static final long UNUSED_AFTER_MILLIS = 60 * 60 * 1000L;

    // In the working folder of a running download. Without it another process removed the folder, and what is in
    // there now came later and is not the whole update.
    private static final String IN_USE_FILE_NAME = "in-use";

    // The working folders of the downloads in this process. Static, because there can be more than one instance.
    private static final Set<String> sWorkingFolders = Collections.synchronizedSet(new HashSet<String>());

    private String mDocumentsDirectory;
    private boolean mVerifyUpdateHash = false;

    // Not private, so that a test does not wait a minute.
    int mDownloadTimeoutMillis = CodePushConstants.DOWNLOAD_TIMEOUT_MILLIS;
    int mPatchTimeoutMillis = CodePushBundlePatch.MAX_MILLIS_WITHOUT_DATA;
    long mMaxPatchMillis = CodePushBundlePatch.MAX_TRY_MILLIS;

    // Null when nobody can read it. Then no patch fits it.
    private CodePushBundlePatch.BinaryBundle mBinaryBundle = null;

    public CodePushUpdateManager(String documentsDirectory) {
        mDocumentsDirectory = documentsDirectory;
    }

    private String getUnzippedFolderPath() {
        return CodePushUtils.appendPathComponent(getCodePushPath(), CodePushConstants.UNZIPPED_FOLDER_NAME);
    }

    private String getDocumentsDirectory() {
        return mDocumentsDirectory;
    }

    private String getCodePushPath() {
        String codePushPath = CodePushUtils.appendPathComponent(getDocumentsDirectory(), CodePushConstants.CODE_PUSH_FOLDER_PREFIX);
        if (CodePush.isUsingTestConfiguration()) {
            codePushPath = CodePushUtils.appendPathComponent(codePushPath, "TestPackages");
        }

        return codePushPath;
    }

    private String getStatusFilePath() {
        return CodePushUtils.appendPathComponent(getCodePushPath(), CodePushConstants.STATUS_FILE);
    }

    public JSONObject getCurrentPackageInfo() {
        String statusFilePath = getStatusFilePath();
        if (!FileUtils.fileAtPathExists(statusFilePath)) {
            return new JSONObject();
        }

        try {
            return CodePushUtils.getJsonObjectFromFile(statusFilePath);
        } catch (IOException e) {
            // Should not happen.
            throw new CodePushUnknownException("Error getting current package info", e);
        }
    }

    public void updateCurrentPackageInfo(JSONObject packageInfo) {
        try {
            CodePushUtils.writeJsonToFile(packageInfo, getStatusFilePath());
        } catch (IOException e) {
            // Should not happen.
            throw new CodePushUnknownException("Error updating current package info", e);
        }
    }

    public String getCurrentPackageFolderPath() {
        JSONObject info = getCurrentPackageInfo();
        String packageHash = info.optString(CodePushConstants.CURRENT_PACKAGE_KEY, null);
        if (packageHash == null) {
            return null;
        }

        return getPackageFolderPath(packageHash);
    }

    public String getCurrentPackageBundlePath(String bundleFileName) {
        String packageFolder = getCurrentPackageFolderPath();
        if (packageFolder == null) {
            return null;
        }

        JSONObject currentPackage = getCurrentPackage();
        if (currentPackage == null) {
            return null;
        }

        String relativeBundlePath = currentPackage.optString(CodePushConstants.RELATIVE_BUNDLE_PATH_KEY, null);
        if (relativeBundlePath == null) {
            return CodePushUtils.appendPathComponent(packageFolder, bundleFileName);
        } else {
            return CodePushUtils.appendPathComponent(packageFolder, relativeBundlePath);
        }
    }

    // An empty file counts too: the phone can lose the content when it loses power. The whole folder can be gone too.
    boolean isBundleMissing(String packageHash, String bundleFileName) {
        if (packageHash == null) {
            return false;
        }

        // More than one look, because another process can replace the folder of the update right now.
        for (int i = 0; i < 3; i++) {
            synchronized (sReplaceLock) {
                if (!looksMissing(packageHash, bundleFileName)) {
                    return false;
                }
            }
            SystemClock.sleep(50);
        }
        return true;
    }

    // False when nobody can know it: the metadata cannot be read, or the name of the bundle comes later.
    private boolean looksMissing(String packageHash, String bundleFileName) {
        File folder = new File(getPackageFolderPath(packageHash));
        if (!folder.exists()) {
            return true;
        }
        JSONObject updatePackage = getPackage(packageHash);
        if (updatePackage == null) {
            return false;
        }
        String bundlePath = updatePackage.optString(CodePushConstants.RELATIVE_BUNDLE_PATH_KEY, bundleFileName);
        return bundlePath != null && new File(folder, bundlePath).length() == 0;
    }

    public String getPackageFolderPath(String packageHash) {
        return CodePushUtils.appendPathComponent(getCodePushPath(), packageHash);
    }

    public String getCurrentPackageHash() {
        JSONObject info = getCurrentPackageInfo();
        return info.optString(CodePushConstants.CURRENT_PACKAGE_KEY, null);
    }

    public String getPreviousPackageHash() {
        JSONObject info = getCurrentPackageInfo();
        return info.optString(CodePushConstants.PREVIOUS_PACKAGE_KEY, null);
    }

    public JSONObject getCurrentPackage() {
        String packageHash = getCurrentPackageHash();
        if (packageHash == null) {
            return null;
        }

        return getPackage(packageHash);
    }

    public JSONObject getPreviousPackage() {
        String packageHash = getPreviousPackageHash();
        if (packageHash == null) {
            return null;
        }

        return getPackage(packageHash);
    }

    public JSONObject getPackage(String packageHash) {
        String folderPath = getPackageFolderPath(packageHash);
        String packageFilePath = CodePushUtils.appendPathComponent(folderPath, CodePushConstants.PACKAGE_FILE_NAME);
        synchronized (sReplaceLock) {
            try {
                return CodePushUtils.getJsonObjectFromFile(packageFilePath);
            } catch (IOException e) {
                return null;
            }
        }
    }

    void setBinaryBundle(CodePushBundlePatch.BinaryBundle binaryBundle) {
        mBinaryBundle = binaryBundle;
    }

    void setVerifyUpdateHash(boolean verifyUpdateHash) {
        mVerifyUpdateHash = verifyUpdateHash;
    }

    // Some servers and older versions of the CLI send another hash, so by default the update is only logged.
    private void checkHashOfFullUpdate(Runnable check) {
        try {
            check.run();
        } catch (RuntimeException e) {
            if (mVerifyUpdateHash) {
                throw e;
            }
            CodePushUtils.log(e);
            CodePushUtils.log("The hash of the update does not match its content. The update is installed, because CodePushVerifyUpdateHash is off.");
        }
    }

    // The hash becomes the name of a folder next to the other updates, and an old folder with this name is
    // deleted before the download. So it must be one name, and none that the library uses there itself.
    // Every other format is allowed, because not all servers use the hash of the CLI.
    private static boolean isUsablePackageHash(Object packageHash) {
        return packageHash instanceof String
                && !((String) packageHash).contains("/")
                && !((String) packageHash).contains("\0")
                // FileUtils.writeStringToFile writes a file under the name with ".new" first.
                && !Arrays.asList("", ".", "..", CodePushConstants.STATUS_FILE, CodePushConstants.STATUS_FILE + ".new",
                        CodePushBundlePatch.TRIED_FILE_NAME, CodePushBundlePatch.TRIED_FILE_NAME + ".new",
                        CodePushConstants.DOWNLOAD_FILE_NAME, CodePushConstants.UNZIPPED_FOLDER_NAME).contains(packageHash);
    }

    /** Returns the result of the patch of the bundle, or null when the server sent none. */
    public String downloadPackage(JSONObject updatePackage, String expectedBundleFileName,
                                  DownloadProgressCallback progressCallback,
                                  String stringPublicKey) throws IOException {
        // The hash comes from the server and names the folder, so it must not lead into another update.
        String newUpdateHash = updatePackage.optString(CodePushConstants.PACKAGE_HASH_KEY, "");
        if (stringPublicKey != null && !CodePushUpdateUtils.isContentHash(newUpdateHash)) {
            throw new CodePushInvalidUpdateException("The update was refused. Public key was provided but \"" + newUpdateHash + "\" is not the hash of a signed update.",
                    CodePushInvalidUpdateException.SIGNATURE_MISSING);
        }

        Object packageHash = updatePackage.opt(CodePushConstants.PACKAGE_HASH_KEY);
        if (!isUsablePackageHash(packageHash)) {
            // Not a CodePushInvalidUpdateException, because that one puts the update on the list of failed updates.
            throw new CodePushUnknownException("The update has no usable packageHash: " + packageHash);
        }

        // Out of the package first, because that one is saved with the update.
        Object patches = updatePackage.remove(CodePushBundlePatch.PATCHES_KEY);

        // A patch and the full update after it use the same folder, because clearUpdates ends the download by removing it.
        File workingFolder = createWorkingFolder();
        String patchResult;
        try {
            new File(workingFolder, IN_USE_FILE_NAME).createNewFile();
            patchResult = downloadInWorkingFolder(updatePackage, expectedBundleFileName, progressCallback, stringPublicKey, workingFolder, patches);
        } catch (IOException | RuntimeException | VirtualMachineError e) {
            boolean isFolderRemoved = !isInUse(workingFolder);
            // Nothing of an update that was not verified may stay on the disk.
            deleteWorkingFolder(workingFolder);
            if (isFolderRemoved && e instanceof CodePushInvalidUpdateException) {
                // The check found missing files. That says nothing about the update, so it must not be blocked.
                throw filesWereRemoved(e);
            }
            throw e;
        }
        deleteWorkingFolder(workingFolder);
        return patchResult;
    }

    private String downloadInWorkingFolder(JSONObject updatePackage, String expectedBundleFileName,
                                           DownloadProgressCallback progressCallback,
                                           String stringPublicKey, File workingFolder, Object patches) throws IOException {
        // The server sends the files that changed since this version, also when a failed patch comes before them.
        String installedHash = null;
        try {
            installedHash = getCurrentPackageHash();
        } catch (RuntimeException e) {
            // Only changed files need the installed version, and for them it is read again.
            CodePushUtils.log(e);
        }

        CodePushBundlePatch patch = null;
        if (patches != null) {
            patch = findPatch(patches, updatePackage.optString(CodePushConstants.PACKAGE_HASH_KEY), expectedBundleFileName);
            if (!isInUse(workingFolder)) {
                throw filesWereRemoved(null);
            }
        }
        if (patch != null && patch.url != null) {
            try {
                patch.startTry(mMaxPatchMillis);
                downloadAndCheckPackage(updatePackage, expectedBundleFileName, progressCallback, stringPublicKey, workingFolder, installedHash, patch);
                patch.succeeded();
                return patch.getResult();
            } catch (IOException | RuntimeException | VirtualMachineError e) {
                if (!isInUse(workingFolder)) {
                    throw filesWereRemoved(e);
                }
                // Also when the update was refused. Only the full update can say that the update itself is wrong.
                patch.failed(e);
                if (e instanceof InstalledVersionChangedException) {
                    throw e;
                }
                // Of the patch. The full update can be a bundle without a folder.
                updatePackage.remove(CodePushConstants.RELATIVE_BUNDLE_PATH_KEY);
                emptyWorkingFolder(workingFolder);
            }
        }
        downloadAndCheckPackage(updatePackage, expectedBundleFileName, progressCallback, stringPublicKey, workingFolder, installedHash, null);
        return patch == null ? null : patch.getResult();
    }

    // Says nothing about the update, so it must not be blocked.
    private static class InstalledVersionChangedException extends IOException {
        InstalledVersionChangedException() {
            super("The installed version changed during the download, so the changed files do not fit to it.");
        }
    }

    private static IOException filesWereRemoved(Throwable cause) {
        return new IOException("The files of the download were removed in the middle", cause);
    }

    private static boolean isInUse(File workingFolder) {
        return new File(workingFolder, IN_USE_FILE_NAME).exists();
    }

    private CodePushBundlePatch findPatch(Object patches, String updateHash, String bundleFileName) {
        String currentBundle = null;
        try {
            currentBundle = getCurrentPackageBundlePath(bundleFileName);
        } catch (RuntimeException e) {
            // The full update does not need the installed one.
            CodePushUtils.log(e);
        }
        return CodePushBundlePatch.find(patches, updateHash, getCodePushPath(),
                currentBundle == null ? null : new File(currentBundle), mBinaryBundle);
    }

    // Each download has its own folder. After a reload of the app an old download still runs next to the new one,
    // and another process of the app can download too.
    private File createWorkingFolder() throws IOException {
        File folder = new File(getUnzippedFolderPath(), UUID.randomUUID().toString());
        // Before the folder is there, so that the cleanup never removes it.
        sWorkingFolders.add(folder.getPath());
        // Another download that ends can delete the empty folder above in between.
        for (int i = 0; i < 10; i++) {
            if (folder.mkdirs()) {
                return folder;
            }
        }
        sWorkingFolders.remove(folder.getPath());
        throw new IOException("Unable to create the folder " + folder);
    }

    private void deleteWorkingFolder(File folder) {
        // First away with one call, because a process that the system froze for a long time can go on right now and
        // put the folder in the place of an update.
        File unused = new File(folder.getPath() + ".unused");
        FileUtils.deleteFileOrFolderSilently(folder.renameTo(unused) ? unused : folder);
        sWorkingFolders.remove(folder.getPath());
        // Only works when no other download has a folder in it.
        new File(getUnzippedFolderPath()).delete();
    }

    // For the full update after a failed patch. The folder stays in use.
    private static void emptyWorkingFolder(File folder) throws IOException {
        File[] files = folder.listFiles();
        if (files == null) {
            throw new IOException("Unable to read the folder " + folder);
        }
        for (File file : files) {
            if (file.getName().equals(IN_USE_FILE_NAME)) {
                continue;
            }
            FileUtils.deleteFileOrFolderSilently(file);
            if (file.exists()) {
                // What stays would be taken for a part of the full update.
                throw new IOException("Unable to delete " + file);
            }
        }
    }

    // For a download whose process ended. Another process of the app can run a download now, and a release build
    // does not show that process to this one. So only the time of the last write says if a folder is still used.
    void deleteLeftoversOfEarlierProcess() {
        // From an older version of the library.
        FileUtils.deleteDirectoryAtPath(CodePushUtils.appendPathComponent(getCodePushPath(), CodePushConstants.DOWNLOAD_FILE_NAME));

        File[] folders = new File(getUnzippedFolderPath()).listFiles();
        if (folders == null) {
            return;
        }
        for (File folder : folders) {
            if (!sWorkingFolders.contains(folder.getPath()) && !isWrittenRecently(folder)) {
                deleteWorkingFolder(folder);
            }
        }
    }

    // A time that cannot be read (0) and a time more than an hour ahead do not count, so that no folder stays
    // for ever. The files of the folder count too, because writing into a file does not change the folder.
    private static boolean isWrittenRecently(File file) {
        long time = file.lastModified();
        if (Math.abs(System.currentTimeMillis() - time) < UNUSED_AFTER_MILLIS) {
            return true;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                if (isWrittenRecently(child)) {
                    return true;
                }
            }
        }
        return false;
    }

    // The old folder can be the running update or the one to go back to. So it is moved away and not deleted first.
    private void replaceUpdateFolder(File workingFolder, String folderPath) throws IOException {
        File newFolder = new File(workingFolder, "update");
        File folder = new File(folderPath);
        File inUse = new File(workingFolder, IN_USE_FILE_NAME);
        synchronized (sReplaceLock) {
            if (!isInUse(workingFolder)) {
                throw new IOException("Another process or clearUpdates() removed the files of the download " + workingFolder);
            }
            // The next lines need the folder a moment longer.
            inUse.setLastModified(System.currentTimeMillis());
            // More than one try, because another process has another lock. Its update is complete too.
            for (int i = 0; i < 10; i++) {
                File oldFolder = new File(workingFolder, "replaced" + i);
                boolean isReplaced = folder.renameTo(oldFolder);
                if (newFolder.renameTo(folder)) {
                    return;
                }
                if (isReplaced) {
                    oldFolder.renameTo(folder);
                }
            }
        }
        throw new IOException("Unable to move the update to " + folderPath);
    }

    // For example the login page of a Wi-Fi or the error page of a proxy. No JavaScript starts with "<".
    private static boolean isWebPage(File file) throws IOException {
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            int next = in.read();
            // The byte order mark of UTF-8.
            if (next == 0xEF && in.read() == 0xBB && in.read() == 0xBF) {
                next = in.read();
            }
            while (next == ' ' || next == '\t' || next == '\r' || next == '\n') {
                next = in.read();
            }
            return next == '<';
        }
    }

    // Some file stores put an access token there, and apps send the errors of a download to their error service.
    private static String withoutParameters(String url) {
        return url == null ? null : url.replaceFirst("(?s)[?#].*", "");
    }

    // A server that sends its headers byte by byte never runs into the limit for one read, and nobody can count
    // these bytes. More than once, because there can be no connection yet.
    private static Timer disconnectAtTheEndOfTheTry(HttpURLConnection connection, CodePushBundlePatch patch) {
        Timer timer = new Timer("CodePushPatchLimit", true);
        timer.schedule(new TimerTask() {
            @Override
            public void run() {
                try {
                    connection.disconnect();
                } catch (RuntimeException e) {
                    // It can come in the middle of the connect. An exception here would end the app.
                    CodePushUtils.log(e);
                }
            }
        }, patch.getMillisLeft(), 1000);
        return timer;
    }

    // With a patch the update comes from the address of the patch.
    private void downloadAndCheckPackage(JSONObject updatePackage, String expectedBundleFileName,
                                         DownloadProgressCallback progressCallback,
                                         String stringPublicKey, File workingFolder,
                                         String installedHash, CodePushBundlePatch patch) throws IOException {
        String newUpdateHash = updatePackage.optString(CodePushConstants.PACKAGE_HASH_KEY);
        // The update is built here. It gets its own folder only when it is complete and checked.
        String newUpdateFolderPath = new File(workingFolder, "update").getPath();
        String newUpdateMetadataPath = CodePushUtils.appendPathComponent(newUpdateFolderPath, CodePushConstants.PACKAGE_FILE_NAME);

        String downloadUrlString = patch != null ? patch.url : updatePackage.optString(CodePushConstants.DOWNLOAD_URL_KEY, null);
        HttpURLConnection connection = null;
        Timer endOfTry = null;
        BufferedInputStream bin = null;
        FileOutputStream fos = null;
        BufferedOutputStream bout = null;
        File downloadFile = null;
        boolean isZip = false;
        boolean isLengthUnknown = false;
        // An app can take the completed event for the end of the download, but after a patch the full update can follow.
        DownloadProgress heldBackProgress = null;

        // Download the file while checking if it is a zip and notifying client of progress.
        try {
            URL downloadUrl = new URL(downloadUrlString);
            connection = (HttpURLConnection) (downloadUrl.openConnection());

            if (android.os.Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP &&
                downloadUrl.toString().startsWith("https")) {
                try {
                    ((HttpsURLConnection)connection).setSSLSocketFactory(new TLSSocketFactory());
                } catch (Exception e) {
                    throw new CodePushUnknownException("Error set SSLSocketFactory. ", e);
                }
            }

            // Without a limit a dead connection keeps sync() busy until the process ends.
            int timeoutMillis = patch != null ? mPatchTimeoutMillis : mDownloadTimeoutMillis;
            connection.setConnectTimeout(timeoutMillis);
            connection.setReadTimeout(timeoutMillis);
            if (patch != null) {
                endOfTry = disconnectAtTheEndOfTheTry(connection, patch);
            }
            connection.setRequestProperty("Accept-Encoding", "identity");
            // For example a redirect from https to http, which is not followed, or a part of the file. Before the
            // stream, because its error for a status like 404 has the whole address.
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                throw new IOException("Received status " + connection.getResponseCode() + " from " + withoutParameters(downloadUrlString));
            }
            bin = new BufferedInputStream(connection.getInputStream());

            long totalBytes = connection.getContentLength();
            long receivedBytes = 0;

            downloadFile = new File(workingFolder, CodePushConstants.DOWNLOAD_FILE_NAME);
            fos = new FileOutputStream(downloadFile);
            bout = new BufferedOutputStream(fos, CodePushConstants.DOWNLOAD_BUFFER_SIZE);
            byte[] data = new byte[CodePushConstants.DOWNLOAD_BUFFER_SIZE];
            byte[] header = new byte[4];

            int numBytesRead = 0;
            while ((numBytesRead = bin.read(data, 0, CodePushConstants.DOWNLOAD_BUFFER_SIZE)) >= 0) {
                if (patch != null) {
                    patch.checkTime();
                }
                if (receivedBytes < 4) {
                    for (int i = 0; i < numBytesRead; i++) {
                        int headerOffset = (int) (receivedBytes) + i;
                        if (headerOffset >= 4) {
                            break;
                        }

                        header[headerOffset] = data[i];
                    }
                }

                receivedBytes += numBytesRead;
                bout.write(data, 0, numBytesRead);
                DownloadProgress progress = new DownloadProgress(totalBytes, receivedBytes, patch != null);
                if (patch != null && progress.isCompleted()) {
                    heldBackProgress = progress;
                } else {
                    progressCallback.call(progress);
                }
            }

            // The length is -1 when the server or a proxy does not send it.
            if (totalBytes >= 0 && totalBytes != receivedBytes) {
                throw new CodePushUnknownException("Received " + receivedBytes + " bytes, expected " + totalBytes);
            }

            isZip = ByteBuffer.wrap(header).getInt() == 0x504b0304;
            isLengthUnknown = totalBytes < 0;
            // Nothing at all is never an update, also when the server says so.
            if (receivedBytes == 0 || (isLengthUnknown && receivedBytes < header.length)) {
                throw new IOException("The download ended after " + receivedBytes + " bytes.");
            }
        } catch (MalformedURLException e) {
            throw new CodePushMalformedDataException(withoutParameters(downloadUrlString), e);
        } catch (IOException | RuntimeException e) {
            if (patch != null) {
                // The end of the try closes the connection, and that looks like any broken download.
                patch.checkTime();
            }
            throw e;
        } finally {
            if (endOfTry != null) {
                endOfTry.cancel();
            }
            try {
                if (bout != null) bout.close();
                if (fos != null) fos.close();
                if (bin != null) bin.close();
                if (connection != null) connection.disconnect();
            } catch (IOException e) {
                throw new CodePushUnknownException("Error closing IO resources.", e);
            }
        }

        // Before the check of the signature, because that one blocks the update.
        if (!isZip && isWebPage(downloadFile)) {
            throw new IOException("Received a web page and not an update from " + withoutParameters(downloadUrlString));
        }

        if (patch != null && !isZip) {
            throw new IOException("Received no zip file from " + withoutParameters(downloadUrlString));
        }

        if (isZip) {
            // Unzip the downloaded file and then delete the zip
            String unzippedFolderPath = new File(workingFolder, "content").getPath();
            try {
                if (isLengthUnknown) {
                    FileUtils.checkZipIsWhole(downloadFile);
                }
                FileUtils.unzipFile(downloadFile, unzippedFolderPath);
            } catch (ZipException e) {
                // A damaged zip can be whole the next time, a zip with such a name cannot.
                FileUtils.checkZipHasNoRefusedName(downloadFile);
                throw e;
            }
            FileUtils.deleteFileOrFolderSilently(downloadFile);

            if (patch != null) {
                patch.apply(new File(unzippedFolderPath), workingFolder, expectedBundleFileName);
            }

            // Merge contents with current update based on the manifest
            String diffManifestFilePath = CodePushUtils.appendPathComponent(unzippedFolderPath,
                    CodePushConstants.DIFF_MANIFEST_FILE_NAME);
            boolean isDiffUpdate = FileUtils.fileAtPathExists(diffManifestFilePath);
            if (isDiffUpdate) {
                String currentPackageFolderPath = getCurrentPackageFolderPath();
                CodePushUpdateUtils.copyNecessaryFilesFromCurrentPackage(diffManifestFilePath, currentPackageFolderPath, newUpdateFolderPath);
                // After the copy, because a rollback can also come during it. It has the lock until all is written.
                synchronized (sInstallLock) {
                    if (!Objects.equals(installedHash, getCurrentPackageHash())) {
                        throw new InstalledVersionChangedException();
                    }
                }
                File diffManifestFile = new File(diffManifestFilePath);
                diffManifestFile.delete();
            }

            // A folder with metadata counts as an update. So remove what the update brought. Its own metadata
            // is written after all checks. A diff update started as a copy of the running update, so until here
            // it had the metadata of that one, with the content of that one.
            for (String folderPath : new String[]{unzippedFolderPath, newUpdateFolderPath}) {
                File metadataFile = new File(folderPath, CodePushConstants.PACKAGE_FILE_NAME);
                if (metadataFile.exists()) {
                    metadataFile.delete();
                }
            }

            // Without a folder to merge with, a move needs no second copy on the disk.
            if (new File(newUpdateFolderPath).exists() || !new File(unzippedFolderPath).renameTo(new File(newUpdateFolderPath))) {
                FileUtils.copyDirectoryContents(unzippedFolderPath, newUpdateFolderPath);
                FileUtils.deleteFileAtPathSilently(unzippedFolderPath);
            }

            // For zip updates, we need to find the relative path to the jsBundle and save it in the
            // metadata so that we can find and run it easily the next time.
            String relativeBundlePath = CodePushUpdateUtils.findJSBundleInUpdateContents(newUpdateFolderPath, expectedBundleFileName);

            if (relativeBundlePath == null) {
                throw new CodePushInvalidUpdateException("Update is invalid - A JS bundle file named \"" + expectedBundleFileName + "\" could not be found within the downloaded contents. Please check that you are releasing your CodePush updates using the exact same JS bundle file name that was shipped with your app's binary.");
            } else if (new File(newUpdateFolderPath, relativeBundlePath).length() == 0) {
                // The start would take it for a file that the phone lost, and the update would come again and again.
                throw new CodePushInvalidUpdateException("Update is invalid - The JS bundle file \"" + relativeBundlePath + "\" is empty.");
            } else {
                if (isDiffUpdate) {
                    CodePushUtils.log("Applying diff update.");
                } else {
                    CodePushUtils.log("Applying full update.");
                }

                boolean isSignatureVerificationEnabled = (stringPublicKey != null);

                String signaturePath = CodePushUpdateUtils.getSignatureFilePath(newUpdateFolderPath);
                boolean isSignatureAppearedInBundle = FileUtils.fileAtPathExists(signaturePath);

                if (isSignatureVerificationEnabled) {
                    if (isSignatureAppearedInBundle) {
                        CodePushUpdateUtils.verifyFolderHash(newUpdateFolderPath, newUpdateHash);
                        CodePushUpdateUtils.verifyUpdateSignature(newUpdateFolderPath, newUpdateHash, stringPublicKey);
                        CodePushUpdateUtils.verifyBundleIsSigned(relativeBundlePath);
                    } else {
                        throw new CodePushInvalidUpdateException(
                                "Error! Public key was provided but there is no JWT signature within app bundle to verify. " +
                                "Possible reasons, why that might happen: \n" +
                                "1. You've been released CodePush bundle update using version of CodePush CLI that is not support code signing.\n" +
                                "2. You've been released CodePush bundle update without providing --privateKeyPath option.",
                                CodePushInvalidUpdateException.SIGNATURE_MISSING
                        );
                    }
                } else {
                    if (isSignatureAppearedInBundle) {
                        CodePushUtils.log(
                                "Warning! JWT signature exists in codepush update but code integrity check couldn't be performed because there is no public key configured. " +
                                "Please ensure that public key is properly configured within your application."
                        );
                        CodePushUpdateUtils.verifyFolderHash(newUpdateFolderPath, newUpdateHash);
                    } else {
                        // A server that makes patches knows the hash of the content. The full update is still there.
                        if (isDiffUpdate || patch != null) {
                            CodePushUpdateUtils.verifyFolderHash(newUpdateFolderPath, newUpdateHash);
                        } else {
                            checkHashOfFullUpdate(() -> CodePushUpdateUtils.verifyFolderHash(newUpdateFolderPath, newUpdateHash));
                        }
                    }
                }

                CodePushUtils.setJSONValueForKey(updatePackage, CodePushConstants.RELATIVE_BUNDLE_PATH_KEY, relativeBundlePath);
            }
        } else if (stringPublicKey != null) {
            throw new CodePushInvalidUpdateException("The update was refused. Public key was provided but the update is not a zip file, so it has no signature to verify.",
                    CodePushInvalidUpdateException.SIGNATURE_MISSING);
        } else {
            String downloadFilePath = downloadFile.getPath();
            checkHashOfFullUpdate(() -> CodePushUpdateUtils.verifyFileHash(downloadFilePath, newUpdateHash));

            // File is a jsbundle, move it to a folder with the packageHash as its name
            FileUtils.moveFile(downloadFile, newUpdateFolderPath, expectedBundleFileName);
        }

        // Save metadata to the folder.
        CodePushUtils.writeJsonToFile(updatePackage, newUpdateMetadataPath);

        replaceUpdateFolder(workingFolder, getPackageFolderPath(newUpdateHash));

        if (heldBackProgress != null) {
            progressCallback.call(heldBackProgress);
        }
    }

    public void installPackage(JSONObject updatePackage, boolean removePendingUpdate) {
        String packageHash = updatePackage.optString(CodePushConstants.PACKAGE_HASH_KEY, null);
        JSONObject info = getCurrentPackageInfo();

        String currentPackageHash = info.optString(CodePushConstants.CURRENT_PACKAGE_KEY, null);
        if (packageHash != null && packageHash.equals(currentPackageHash)) {
            // The current package is already the one being installed, so we should no-op.
            return;
        }

        String unusedPackageHash = currentPackageHash;
        if (!removePendingUpdate) {
            unusedPackageHash = getPreviousPackageHash();
            CodePushUtils.setJSONValueForKey(info, CodePushConstants.PREVIOUS_PACKAGE_KEY, info.optString(CodePushConstants.CURRENT_PACKAGE_KEY, null));
        }

        CodePushUtils.setJSONValueForKey(info, CodePushConstants.CURRENT_PACKAGE_KEY, packageHash);
        updateCurrentPackageInfo(info);

        // Only now, because the line above fails without free space, and then the old state stays valid.
        // After a pending update was replaced by the running one, that one is the current and the previous update.
        if (unusedPackageHash != null && !unusedPackageHash.equals(packageHash)
                && !unusedPackageHash.equals(info.optString(CodePushConstants.PREVIOUS_PACKAGE_KEY, null))) {
            FileUtils.deleteDirectoryAtPath(getPackageFolderPath(unusedPackageHash));
        }
    }

    public void rollbackPackage() {
        rollbackPackage(getCurrentPackageHash());
    }

    // Another process of the app can go back at the same time. Then the current update is the good one already.
    void rollbackPackage(String failedHash) {
        JSONObject info = getCurrentPackageInfo();
        String currentPackageHash = info.optString(CodePushConstants.CURRENT_PACKAGE_KEY, null);
        if (currentPackageHash == null || !currentPackageHash.equals(failedHash)) {
            return;
        }
        FileUtils.deleteDirectoryAtPath(getPackageFolderPath(failedHash));
        String previousPackageHash = info.optString(CodePushConstants.PREVIOUS_PACKAGE_KEY, null);
        // The same update as both is no way back: it just failed, and its files are gone.
        boolean isSame = currentPackageHash.equals(previousPackageHash);
        CodePushUtils.setJSONValueForKey(info, CodePushConstants.CURRENT_PACKAGE_KEY, isSame ? null : previousPackageHash);
        CodePushUtils.setJSONValueForKey(info, CodePushConstants.PREVIOUS_PACKAGE_KEY, null);
        updateCurrentPackageInfo(info);
    }

    public void downloadAndReplaceCurrentBundle(String remoteBundleUrl, String bundleFileName) throws IOException {
        URL downloadUrl;
        HttpURLConnection connection = null;
        BufferedInputStream bin = null;
        FileOutputStream fos = null;
        BufferedOutputStream bout = null;
        try {
            downloadUrl = new URL(remoteBundleUrl);
            connection = (HttpURLConnection) (downloadUrl.openConnection());
            bin = new BufferedInputStream(connection.getInputStream());
            File downloadFile = new File(getCurrentPackageBundlePath(bundleFileName));
            downloadFile.delete();
            fos = new FileOutputStream(downloadFile);
            bout = new BufferedOutputStream(fos, CodePushConstants.DOWNLOAD_BUFFER_SIZE);
            byte[] data = new byte[CodePushConstants.DOWNLOAD_BUFFER_SIZE];
            int numBytesRead = 0;
            while ((numBytesRead = bin.read(data, 0, CodePushConstants.DOWNLOAD_BUFFER_SIZE)) >= 0) {
                bout.write(data, 0, numBytesRead);
            }
        } catch (MalformedURLException e) {
            throw new CodePushMalformedDataException(remoteBundleUrl, e);
        } finally {
            try {
                if (bout != null) bout.close();
                if (fos != null) fos.close();
                if (bin != null) bin.close();
                if (connection != null) connection.disconnect();
            } catch (IOException e) {
                throw new CodePushUnknownException("Error closing IO resources.", e);
            }
        }
    }

    public void clearUpdates() {
        // Not while a download moves its update, because half of it could then stay and be installed.
        synchronized (sReplaceLock) {
            // A download can still run. Its marker goes first, so that it never takes a missing file for a wrong update.
            File[] workingFolders = new File(getUnzippedFolderPath()).listFiles();
            if (workingFolders != null) {
                for (File workingFolder : workingFolders) {
                    new File(workingFolder, IN_USE_FILE_NAME).delete();
                }
            }
            FileUtils.deleteDirectoryAtPath(getCodePushPath());
        }
    }
}
