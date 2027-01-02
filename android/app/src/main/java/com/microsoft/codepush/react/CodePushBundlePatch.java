package com.microsoft.codepush.react;

import org.json.JSONArray;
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
 * An IOException here means: use the full update. There is no other exception.
 */
class CodePushBundlePatch {
    static final String PATCHES_KEY = "bundlePatches";
    static final String MANIFEST_FILE_NAME = "codepush-bundle-patch.json";
    // Next to the folders of the updates, so no update may have this name as its hash.
    static final String TRIED_FILE_NAME = "bundle-patch-tried";

    // Another version can mean anything, so it is never used.
    private static final int VERSION = 1;
    private static final int MAX_PATCHES = 32;
    private static final int MAX_MANIFEST_SIZE = 64 * 1024;

    /** The bundle in the app. It can be compressed in the apk, so it can only be read from the start. */
    interface BinaryBundle {
        InputStream open() throws IOException;
    }

    final String url;
    private final String mUpdateHash;
    private final File mTriedFile;
    // Null when the patch is for the bundle in the app.
    private final File mBaseFile;
    private final BinaryBundle mBinaryBundle;

    private CodePushBundlePatch(String url, String updateHash, File triedFile, File baseFile, BinaryBundle binaryBundle) {
        this.url = url;
        mUpdateHash = updateHash;
        mTriedFile = triedFile;
        mBaseFile = baseFile;
        mBinaryBundle = binaryBundle;
    }

    /**
     * The patch for a bundle of this phone, or null. Without patches from the server it does nothing at all.
     *
     * @param currentBundle the bundle of the installed update, or null
     * @param binaryBundle  the bundle in the app, or null
     */
    static CodePushBundlePatch find(JSONObject updatePackage, String codePushPath, File currentBundle, BinaryBundle binaryBundle) {
        JSONArray patches = updatePackage.optJSONArray(PATCHES_KEY);
        if (patches == null) {
            return null;
        }
        String currentHash = null;
        String binaryHash = null;
        try {
            String updateHash = updatePackage.getString(CodePushConstants.PACKAGE_HASH_KEY);
            File triedFile = new File(codePushPath, TRIED_FILE_NAME);
            if (triedFile.exists() && FileUtils.readFileToString(triedFile.getPath()).trim().equals(updateHash)) {
                CodePushUtils.log("The patch of this update was tried before. Using the full update.");
                return null;
            }

            for (int i = 0; i < Math.min(patches.length(), MAX_PATCHES); i++) {
                JSONObject patch = patches.optJSONObject(i);
                if (patch == null || patch.optInt("version") != VERSION) {
                    continue;
                }
                String baseHash = patch.optString("baseHash");
                String url = patch.optString("url");
                if (baseHash.isEmpty() || url.isEmpty()) {
                    continue;
                }
                if (currentHash == null) {
                    currentHash = currentBundle != null && currentBundle.isFile() ? hash(new FileInputStream(currentBundle), null) : "";
                }
                if (baseHash.equals(currentHash)) {
                    return new CodePushBundlePatch(url, updateHash, triedFile, currentBundle, null);
                }
                if (binaryHash == null) {
                    binaryHash = binaryBundle != null ? hash(binaryBundle.open(), null) : "";
                }
                if (baseHash.equals(binaryHash)) {
                    return new CodePushBundlePatch(url, updateHash, triedFile, null, binaryBundle);
                }
            }
        } catch (Exception | OutOfMemoryError e) {
            CodePushUtils.log(e);
        }
        return null;
    }

    /**
     * Replaces the patch in the unzipped update by the bundle.
     *
     * @param workingFolder gets the temporary files. The caller deletes it.
     */
    void apply(File unzippedFolder, File workingFolder, String expectedBundleFileName) throws IOException {
        try {
            replacePatch(unzippedFolder, workingFolder, expectedBundleFileName);
        } catch (RuntimeException | OutOfMemoryError e) {
            // For example CodePushInvalidUpdateException, which puts an update on the list of failed updates.
            throw new IOException("Unable to apply the patch of the update.", e);
        }
    }

    private void replacePatch(File unzippedFolder, File workingFolder, String expectedBundleFileName) throws IOException {
        // First of all. When the process ends in here, for example without memory, the next start must not do
        // the same again. So each update has one try, also when the patch is only damaged.
        FileUtils.writeStringToFile(mUpdateHash, mTriedFile.getPath());

        File manifestFile = new File(unzippedFolder, MANIFEST_FILE_NAME);
        if (!manifestFile.isFile() || manifestFile.length() > MAX_MANIFEST_SIZE) {
            throw new IOException("The update has no usable " + MANIFEST_FILE_NAME);
        }
        JSONObject manifest = CodePushUtils.getJsonObjectFromFile(manifestFile.getPath());
        File bundle = new File(FileUtils.validateFileName(manifest.optString("bundle"), unzippedFolder));
        File patch = new File(FileUtils.validateFileName(manifest.optString("patch"), unzippedFolder));
        long size = manifest.optLong("size", -1);
        if (manifest.optInt("version") != VERSION || !bundle.getName().equals(expectedBundleFileName) || bundle.exists()) {
            throw new IOException("The " + MANIFEST_FILE_NAME + " of the update is not valid.");
        }

        File base = mBaseFile;
        if (base == null) {
            base = new File(workingFolder, "base.bundle");
            hash(mBinaryBundle.open(), new FileOutputStream(base));
        }
        File newBundle = new File(workingFolder, "patched.bundle");
        String newHash = BundlePatcher.patch(base, patch, newBundle, size);
        if (!newHash.equals(manifest.optString("hash"))) {
            throw new IOException("The patch gave another bundle than the one of the update.");
        }

        if (!newBundle.renameTo(bundle) || !patch.delete() || !manifestFile.delete()) {
            throw new IOException("Unable to replace the patch by the bundle.");
        }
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
