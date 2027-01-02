package com.microsoft.codepush.react;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * An update whose JavaScript bundle comes as a patch for a bundle that the phone already has.
 *
 * The server names the patches next to the full update:
 *
 *   "bundlePatches": [{ "version": 1, "baseHash": "<SHA-256 of the old bundle>", "url": "https://..." }]
 *
 * The zip at this url has the files of the update (or those of a diff update, with its hotcodepush.json), only
 * the bundle is replaced by a patch and this codepush-bundle-patch.json:
 *
 *   { "version": 1, "bundle": "CodePush/index.android.bundle", "patch": "CodePush/index.android.bundle.patch",
 *     "hash": "<SHA-256 of the new bundle>", "size": 12345678 }
 *
 * After apply() the folder is what the zip without a patch gives, and all checks of an update follow as always.
 * Every exception here means: use the full update.
 *
 * The caller: find(), and with a url startTry(), download, unzip, apply(), all checks, then succeeded(). After any
 * exception failed(). JavaScript gets the result, so that the server can learn that its patches do not work.
 */
class CodePushBundlePatch {
    static final String PATCHES_KEY = "bundlePatches";
    static final String RESULT_KEY = "bundlePatchResult";
    static final String MANIFEST_FILE_NAME = "codepush-bundle-patch.json";
    // Next to the folders of the updates, so no update may have this name as its hash.
    static final String TRIED_FILE_NAME = "bundle-patch-tried";

    // Another version can mean anything, so it is never used. JavaScript reads it too, to know that patches work here.
    static final int VERSION = 1;

    // The results. The server can get them, so the names never change.
    static final String APPLIED = "applied";
    // No patch in the list is for a bundle of this phone.
    static final String NO_MATCH = "no_match";
    // The process ended during the try.
    static final String INTERRUPTED = "interrupted";
    // No answer, an error of the server, no whole zip, or no free space for it.
    static final String DOWNLOAD_FAILED = "download_failed";
    // The patch or its manifest cannot be used.
    static final String PATCH_REFUSED = "patch_refused";
    // The patch gave another bundle than the one of the update.
    static final String HASH_WRONG = "hash_wrong";
    static final String TOO_SLOW = "too_slow";
    // The bundle was right, but not the rest of the update, for example its signature.
    static final String UPDATE_FAILED = "update_failed";
    // Anything else, for example no free space for the new bundle.
    static final String FAILED = "failed";

    // Longer, and the full update is the better way.
    static final long MAX_TRY_MILLIS = 2 * 60 * 1000L;
    static final int MAX_MILLIS_WITHOUT_DATA = 15 * 1000;

    private static final int MAX_PATCHES = 32;
    private static final int MAX_MANIFEST_SIZE = 64 * 1024;
    // The manifest is one flat object. The brackets in its texts count too, so this leaves some for file names.
    private static final int MAX_MANIFEST_BRACKETS = 16;

    static class PatchException extends IOException {
        final String result;

        PatchException(String result, String message) {
            super(message);
            this.result = result;
        }
    }

    /** The bundle in the app. It can be compressed in the apk, so it can only be read from the start. */
    interface BinaryBundle {
        InputStream open() throws IOException;
    }

    // Null when there is nothing to try. Then the result says why.
    final String url;
    private final String mUpdateHash;
    private final File mTriedFile;
    // Null when the patch is for the bundle in the app.
    private final File mBaseFile;
    private final BinaryBundle mBinaryBundle;

    private long mEndNanos;
    // What an exception means from here on, when it does not say it itself.
    private String mResultOfException = FAILED;
    private String mResult;

    private CodePushBundlePatch(String url, String updateHash, File triedFile, File baseFile, BinaryBundle binaryBundle, String result) {
        this.url = url;
        mUpdateHash = updateHash;
        mTriedFile = triedFile;
        mBaseFile = baseFile;
        mBinaryBundle = binaryBundle;
        mResult = result;
    }

    /**
     * Looks for a patch for a bundle of this phone. Without patches from the server it does nothing and returns null.
     *
     * @param patches       the list of the server, of any type
     * @param currentBundle the bundle of the installed update, or null
     * @param binaryBundle  the bundle in the app, or null
     */
    static CodePushBundlePatch find(Object patches, String updateHash, String codePushPath, File currentBundle, BinaryBundle binaryBundle) {
        if (!(patches instanceof JSONArray) || ((JSONArray) patches).length() == 0) {
            return null;
        }
        File triedFile = new File(codePushPath, TRIED_FILE_NAME);
        String result = NO_MATCH;
        try {
            String earlierResult = resultOfEarlierTry(triedFile, updateHash);
            if (earlierResult != null) {
                CodePushUtils.log("The patch of this update was tried before (" + earlierResult + "). Using the full update.");
                return new CodePushBundlePatch(null, updateHash, triedFile, null, null, earlierResult);
            }

            String currentHash = null;
            String binaryHash = null;
            for (int i = 0; i < Math.min(((JSONArray) patches).length(), MAX_PATCHES); i++) {
                JSONObject patch = ((JSONArray) patches).optJSONObject(i);
                if (patch == null || wholeNumber(patch, "version") != VERSION) {
                    continue;
                }
                String baseHash = text(patch, "baseHash");
                String url = text(patch, "url");
                if (baseHash.isEmpty() || url.isEmpty()) {
                    continue;
                }
                if (currentHash == null) {
                    currentHash = currentBundle != null && currentBundle.isFile() ? hash(new FileInputStream(currentBundle), null) : "";
                }
                if (baseHash.equals(currentHash)) {
                    return new CodePushBundlePatch(url, updateHash, triedFile, currentBundle, null, null);
                }
                if (binaryHash == null) {
                    binaryHash = binaryBundle != null ? hash(binaryBundle.open(), null) : "";
                }
                if (baseHash.equals(binaryHash)) {
                    return new CodePushBundlePatch(url, updateHash, triedFile, null, binaryBundle, null);
                }
            }
        } catch (Exception | VirtualMachineError e) {
            CodePushUtils.log(e);
            result = FAILED;
        }
        return new CodePushBundlePatch(null, updateHash, triedFile, null, null, result);
    }

    // The file has the hash of the update, and its result when the process did not end before.
    private static String resultOfEarlierTry(File triedFile, String updateHash) throws IOException {
        if (!triedFile.exists()) {
            return null;
        }
        String[] lines = FileUtils.readFileToString(triedFile.getPath()).split("\n");
        if (!lines[0].equals(updateHash)) {
            return null;
        }
        return lines.length > 1 ? lines[1] : INTERRUPTED;
    }

    /**
     * Before the request for the patch. The process can end at any moment from there on, for example because the
     * server does not answer and the user closes the app. Then the next start must not do the same again. So each
     * update has one try.
     *
     * Only when the working folder of the download exists: the record is written next to it, in the CodePush folder,
     * and a new install does not have that folder yet.
     */
    void startTry(long maxMillis) throws IOException {
        mEndNanos = System.nanoTime() + maxMillis * 1000 * 1000;
        FileUtils.writeStringToFile(mUpdateHash, mTriedFile.getPath());
        mResultOfException = DOWNLOAD_FAILED;
    }

    /** For the download. A server that sends a little all the time never runs into the limit for one read. */
    void checkTime() throws IOException {
        checkTime(mEndNanos);
    }

    long getMillisLeft() {
        return Math.max(0, (mEndNanos - System.nanoTime()) / (1000 * 1000));
    }

    static void checkTime(long endNanos) throws IOException {
        if (System.nanoTime() - endNanos >= 0) {
            throw new PatchException(TOO_SLOW, "The patch took too long.");
        }
    }

    /**
     * Replaces the patch in the unzipped update by the bundle.
     *
     * @param workingFolder gets the temporary files. The caller deletes it.
     */
    void apply(File unzippedFolder, File workingFolder, String expectedBundleFileName) throws IOException {
        mResultOfException = FAILED;
        try {
            replacePatch(unzippedFolder, workingFolder, expectedBundleFileName);
        } catch (RuntimeException | VirtualMachineError e) {
            // No other type, because CodePushInvalidUpdateException puts an update on the list of failed updates.
            throw new IOException("Unable to apply the patch of the update.", e);
        }
        mResultOfException = UPDATE_FAILED;
    }

    private void replacePatch(File unzippedFolder, File workingFolder, String expectedBundleFileName) throws IOException {
        File manifestFile = new File(unzippedFolder, MANIFEST_FILE_NAME);
        JSONObject manifest = readManifest(manifestFile);
        File bundle = fileInside(unzippedFolder, text(manifest, "bundle"));
        File patch = fileInside(unzippedFolder, text(manifest, "patch"));
        long size = wholeNumber(manifest, "size");
        if (wholeNumber(manifest, "version") != VERSION || !bundle.getName().equals(expectedBundleFileName) || bundle.exists() || !patch.isFile()) {
            throw manifestRefused();
        }

        File base = mBaseFile;
        if (base == null) {
            base = new File(workingFolder, "base.bundle");
            hash(mBinaryBundle.open(), new FileOutputStream(base));
        }
        File newBundle = new File(workingFolder, "patched.bundle");
        String newHash = BundlePatcher.patch(base, patch, newBundle, size, mEndNanos);
        if (!newHash.equals(text(manifest, "hash"))) {
            throw new PatchException(HASH_WRONG, "The patch gave another bundle than the one of the update.");
        }

        if (!newBundle.renameTo(bundle) || !patch.delete() || !manifestFile.delete()) {
            throw new IOException("Unable to replace the patch by the bundle.");
        }
    }

    private static JSONObject readManifest(File file) throws IOException {
        if (!file.isFile() || file.length() > MAX_MANIFEST_SIZE) {
            throw manifestRefused();
        }
        String content = FileUtils.readFileToString(file.getPath());
        // Before the parser, because that one has no limit for the levels.
        if (content.replaceAll("[^\\[{]", "").length() > MAX_MANIFEST_BRACKETS) {
            throw manifestRefused();
        }
        try {
            return new JSONObject(content);
        } catch (JSONException e) {
            throw manifestRefused();
        }
    }

    private static File fileInside(File folder, String name) throws IOException {
        try {
            return new File(FileUtils.validateFileName(name, folder));
        } catch (CodePushInvalidUpdateException e) {
            throw manifestRefused();
        }
    }

    private static IOException manifestRefused() {
        return new PatchException(PATCH_REFUSED, "The update has no usable " + MANIFEST_FILE_NAME);
    }

    /** After all checks of the update. */
    void succeeded() {
        mResult = APPLIED;
        try {
            // Another download can have written its own record in the meantime.
            if (resultOfEarlierTry(mTriedFile, mUpdateHash) != null) {
                mTriedFile.delete();
            }
        } catch (IOException e) {
            // The update is complete. At worst its next download takes the full update.
            CodePushUtils.log(e);
        }
    }

    /** The full update follows. */
    void failed(Throwable problem) {
        CodePushUtils.log(problem);
        mResult = problem instanceof PatchException ? ((PatchException) problem).result : mResultOfException;
        CodePushUtils.log("The update could not be installed with its patch (" + mResult + "). Using the full update.");
        try {
            // The next download tells the result too, because this one can still fail.
            FileUtils.writeStringToFile(mUpdateHash + "\n" + mResult, mTriedFile.getPath());
        } catch (IOException e) {
            CodePushUtils.log(e);
        }
    }

    String getResult() {
        return mResult;
    }

    // The same types as on iOS. optString and optInt also take a number for a text and the other way round.
    private static String text(JSONObject json, String key) {
        Object value = json.opt(key);
        return value instanceof String ? (String) value : "";
    }

    private static long wholeNumber(JSONObject json, String key) {
        Object value = json.opt(key);
        long number = value instanceof Number ? ((Number) value).longValue() : -1;
        return number >= 0 && number == ((Number) value).doubleValue() ? number : -1;
    }

    /** Closes both streams. The copy can be null. */
    private static String hash(InputStream in, OutputStream copy) throws IOException {
        try {
            MessageDigest digest = newDigest();
            byte[] buffer = new byte[64 * 1024];
            for (int count; (count = in.read(buffer)) != -1; ) {
                digest.update(buffer, 0, count);
                if (copy != null) {
                    copy.write(buffer, 0, count);
                }
            }
            return toHex(digest.digest());
        } finally {
            in.close();
            if (copy != null) {
                copy.close();
            }
        }
    }

    static MessageDigest newDigest() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            // Should not happen.
            throw new IOException(e);
        }
    }

    static String toHex(byte[] hash) {
        return String.format("%064x", new java.math.BigInteger(1, hash));
    }
}
