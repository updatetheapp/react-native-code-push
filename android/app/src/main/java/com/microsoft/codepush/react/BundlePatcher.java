package com.microsoft.codepush.react;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipException;

/**
 * Makes a new file from an old file and a patch, from file to file with small buffers.
 *
 * The format comes from bsdiff by Colin Percival, in the version of https://github.com/mendsley/bsdiff, with gzip
 * in place of bzip2:
 *
 *   "ENDSLEY/BSDIFF43", size of the new file, then until this size is reached:
 *     length to add, length to copy, distance to move in the old file (after the added bytes),
 *     the bytes to add to the bytes of the old file, the bytes to copy
 *
 * A number has 8 bytes, the lowest first, and the highest bit is the sign. "hdiffz -SD -BSD" makes it with bzip2.
 * The gzip file has one member and no name in its header, as zlib and "gzip -n" write it.
 *
 * The patch comes from the network, so no number in it is trusted. ios/CodePush/CodePushBundlePatch.m does the same.
 */
class BundlePatcher {
    static final long MAX_SIZE = 256L * 1024 * 1024;

    // Patches between releases of real apps had up to 13,000 steps.
    static final int MAX_STEPS = 200 * 1000;

    private static final byte[] MAGIC = {'E', 'N', 'D', 'S', 'L', 'E', 'Y', '/', 'B', 'S', 'D', 'I', 'F', 'F', '4', '3'};
    private static final int GZIP_HEADER_SIZE = 10;
    private static final int GZIP_TRAILER_SIZE = 8;
    private static final int BUFFER_SIZE = 64 * 1024;

    private final RandomAccessFile mOldFile;
    private final long mOldSize;
    private final InputStream mPatch;
    private final long mEndNanos;

    // A part of the old file. Most steps are short and close to the one before.
    private final byte[] mOldPart = new byte[BUFFER_SIZE];
    private long mOldPartStart = 0;
    private int mOldPartLength = 0;

    private BundlePatcher(RandomAccessFile oldFile, InputStream patch, long endNanos) throws IOException {
        mOldFile = oldFile;
        mOldSize = oldFile.length();
        mPatch = patch;
        mEndNanos = endNanos;
    }

    /**
     * Returns the SHA-256 of the new file. The caller compares it, because a patch on the wrong old file
     * gives a wrong new file and no error.
     *
     * @param endNanos the value of System.nanoTime() at which the work stops with an error
     */
    static String patch(File oldFile, File patchFile, File newFile, long newSize, long endNanos) throws IOException {
        MessageDigest digest = CodePushBundlePatch.newDigest();
        try (RandomAccessFile old = new RandomAccessFile(oldFile, "r");
             GzipFile gzip = new GzipFile(patchFile);
             InputStream patch = new BufferedInputStream(gzip, BUFFER_SIZE);
             OutputStream out = new BufferedOutputStream(new DigestOutputStream(new FileOutputStream(newFile), digest), BUFFER_SIZE)) {
            new BundlePatcher(old, patch, endNanos).run(out, newSize);
            if (patch.read() != -1 || !gzip.wasReadToItsEnd()) {
                throw refused("The patch is damaged.");
            }
        } catch (EOFException | ZipException e) {
            throw refused("The patch is cut off or damaged: " + e.getMessage());
        }
        // After the close, because that writes the last bytes.
        return CodePushBundlePatch.toHex(digest.digest());
    }

    private static IOException refused(String message) {
        return new CodePushBundlePatch.PatchException(CodePushBundlePatch.PATCH_REFUSED, message);
    }

    // Not a GZIPInputStream, because that one goes on with everything that follows. The checksum at the end is not
    // used, because the SHA-256 of the new file says more.
    private static class GzipFile extends InflaterInputStream {
        private final long mSize;

        GzipFile(File file) throws IOException {
            super(openAfterHeader(file), new Inflater(true), BUFFER_SIZE);
            mSize = file.length();
        }

        private static InputStream openAfterHeader(File file) throws IOException {
            InputStream in = new FileInputStream(file);
            byte[] header = new byte[GZIP_HEADER_SIZE];
            // A file gives all bytes at once.
            if (in.read(header) != header.length || header[0] != 0x1f || header[1] != (byte) 0x8b || header[2] != 8 || header[3] != 0) {
                in.close();
                throw refused("The patch has an unknown format.");
            }
            return in;
        }

        boolean wasReadToItsEnd() {
            return GZIP_HEADER_SIZE + inf.getBytesRead() + GZIP_TRAILER_SIZE == mSize;
        }

        @Override
        public void close() throws IOException {
            super.close();
            inf.end();
        }
    }

    private void run(OutputStream out, long newSize) throws IOException {
        for (byte expected : MAGIC) {
            if (mPatch.read() != (expected & 0xff)) {
                throw refused("The patch has an unknown format.");
            }
        }
        if (newSize < 0 || newSize > MAX_SIZE || readNumber() != newSize) {
            throw refused("The patch is for a file of another size.");
        }

        byte[] buffer = new byte[BUFFER_SIZE];
        long oldPosition = 0;
        long left = newSize;
        for (int step = 0; left > 0; step++) {
            CodePushBundlePatch.checkTime(mEndNanos);
            long addLength = readNumber();
            long copyLength = readNumber();
            long move = readNumber();
            if (step >= MAX_STEPS
                    || addLength < 0 || addLength > left
                    || copyLength < 0 || copyLength > left - addLength
                    || addLength > 0 && (oldPosition < 0 || oldPosition > mOldSize - addLength)
                    || move < -MAX_SIZE || move > MAX_SIZE) {
                throw refused("The patch is damaged.");
            }

            for (long todo = addLength; todo > 0; ) {
                int length = (int) Math.min(todo, buffer.length);
                readPatch(buffer, length);
                addOldBytes(buffer, length, oldPosition);
                out.write(buffer, 0, length);
                oldPosition += length;
                todo -= length;
            }
            for (long todo = copyLength; todo > 0; ) {
                int length = (int) Math.min(todo, buffer.length);
                readPatch(buffer, length);
                out.write(buffer, 0, length);
                todo -= length;
            }
            oldPosition += move;
            left -= addLength + copyLength;
        }
    }

    // The caller checked that the old file has these bytes.
    private void addOldBytes(byte[] buffer, int length, long position) throws IOException {
        for (int i = 0; i < length; ) {
            long offset = position + i - mOldPartStart;
            if (offset < 0 || offset >= mOldPartLength) {
                mOldPartLength = 0;
                mOldPartStart = position + i;
                int partLength = (int) Math.min(mOldPart.length, mOldSize - mOldPartStart);
                mOldFile.seek(mOldPartStart);
                mOldFile.readFully(mOldPart, 0, partLength);
                mOldPartLength = partLength;
                offset = 0;
            }
            int end = (int) Math.min(length, i + mOldPartLength - offset);
            for (int j = (int) offset; i < end; i++, j++) {
                buffer[i] += mOldPart[j];
            }
        }
    }

    private long readNumber() throws IOException {
        long number = 0;
        for (int shift = 0; shift < 64; shift += 8) {
            int next = mPatch.read();
            if (next < 0) {
                throw new EOFException("The patch is cut off.");
            }
            number |= (long) next << shift;
        }
        return number >= 0 ? number : -(number & Long.MAX_VALUE);
    }

    private void readPatch(byte[] buffer, int length) throws IOException {
        for (int done = 0; done < length; ) {
            int count = mPatch.read(buffer, done, length - done);
            if (count < 0) {
                throw new EOFException("The patch is cut off.");
            }
            done += count;
        }
    }
}
