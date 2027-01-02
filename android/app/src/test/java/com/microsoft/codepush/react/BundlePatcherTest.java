package com.microsoft.codepush.react;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Base64;
import java.util.Random;

public class BundlePatcherTest {
    // Made by hdiffz 5.1.3 for the files of oldScreens() and newScreens(). ios/CodePushTests has the same one.
    static final String HDIFFZ_PATCH = "H4sIAAAAAAACE3P1cwn2cY3Udwp28XRzMzHez8aAFbxngdDrGFHF50LUNzCMgiEEdkNjkRXKZxoNkqEOlPJSy5V6ofEqBBXkZRjNnYMOJKakpKZoaCpUKxSllpQW5SkYbmIcDZXhAQAmXhbETwcAAA==";
    static final String HASH_OF_NEW_SCREENS = "fe2d95d1345da01ea6c3ee458ab7485edf48be2fa6a3e93641f4874dbbce7f90";

    @Rule
    public final TemporaryFolder files = new TemporaryFolder();

    private long mEndNanos = inOneMinute();

    static String oldScreens() {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            text.append("function screen" + i + "() { return title(" + i * 7 + "); }\n");
        }
        return text.toString();
    }

    @Test
    public void aPatchOfHdiffzGivesTheNewFile() throws IOException {
        byte[] patch = Base64.getDecoder().decode(HDIFFZ_PATCH);

        assertEquals(HASH_OF_NEW_SCREENS, patch(oldScreens().getBytes(), patch, 1727));

        String result = new String(result());
        assertTrue(result, result.startsWith("function screen30()") && result.contains("title(\"new\")"));
    }

    @Test
    public void oldBytesAreAddedMovedAndCopiedAcrossTheBuffers() throws IOException {
        byte[] old = new byte[300_000];
        new Random(1).nextBytes(old);
        byte[] added = new byte[200_000];
        new Random(2).nextBytes(added);
        // Bytes 50,000 to 250,000 with other values, then "abc", then the first 70,000 bytes.
        TestPatch patch = new TestPatch(270_003)
                .step(0, "", 50_000)
                .number(200_000).number(3).number(-250_000).bytes(added).bytes("abc".getBytes())
                .step(70_000, "", 0);
        byte[] expected = new byte[270_003];
        for (int i = 0; i < 200_000; i++) {
            expected[i] = (byte) (old[50_000 + i] + added[i]);
        }
        System.arraycopy("abc".getBytes(), 0, expected, 200_000, 3);
        System.arraycopy(old, 0, expected, 200_003, 70_000);

        patch(old, patch.gzip(), expected.length);

        assertArrayEquals(expected, result());
    }

    @Test
    public void anEmptyOldFileAndAnEmptyNewFileWork() throws IOException {
        patch(new byte[0], new TestPatch(3).step(0, "new", 0).gzip(), 3);
        assertEquals("new", new String(result()));

        patch("old".getBytes(), new TestPatch(0).gzip(), 0);
        assertEquals(0, result().length);
    }

    @Test
    public void aDamagedPatchIsRefused() throws IOException {
        assertRefused("another format", "unknown format", new TestPatch("ENDSLEY/BSDIFF44", 3).step(3, "", 0), 3);
        assertRefused("another size", "another size", new TestPatch(4).step(3, "x", 0), 3);
        assertRefused("longer than the new file", "damaged", new TestPatch(2).step(3, "", 0), 2);
        assertRefused("copies more than the new file", "damaged", new TestPatch(3).step(1, "xyz", 0), 3);
        assertRefused("negative length to add", "damaged", new TestPatch(3).step(-1, "xyz", 0), 3);
        assertRefused("negative length to copy", "damaged", new TestPatch(3).number(3).number(-1).number(0).bytes(new byte[3]), 3);
        assertRefused("behind the old file", "damaged", new TestPatch(3).step(0, "", 1).step(3, "", 0), 3);
        assertRefused("before the old file", "damaged", new TestPatch(3).step(0, "", -1).step(3, "", 0), 3);
        assertRefused("far behind the old file", "damaged", new TestPatch(3).step(0, "", Long.MAX_VALUE).step(3, "", 0), 3);
        assertRefused("lengths with an overflow", "damaged", new TestPatch(3).number(Long.MAX_VALUE).number(Long.MAX_VALUE).number(0), 3);
        assertRefused("without its end", "cut off", new TestPatch(3).step(1, "", 0), 3);
        assertRefused("without the bytes to copy", "cut off", new TestPatch(3).number(0).number(3).number(0), 3);
        assertRefused("larger than any bundle", "another size", new TestPatch(BundlePatcher.MAX_SIZE + 1).step(3, "", 0), BundlePatcher.MAX_SIZE + 1);
        assertRefused("negative size", "another size", new TestPatch(-1), -1);
    }

    @Test
    public void aFileThatIsNotGzipIsRefused() {
        assertThrows(IOException.class, () -> patch("old".getBytes(), "ENDSLEY/BSDIFF43".getBytes(), 3));
        assertThrows(IOException.class, () -> patch("old".getBytes(), new byte[0], 3));
    }

    @Test
    public void everyCutAndEveryChangedByteEndsWithAnErrorOrAnotherHash() throws IOException {
        byte[] patch = Base64.getDecoder().decode(HDIFFZ_PATCH);
        for (int i = 0; i < patch.length; i++) {
            byte[] changed = patch.clone();
            changed[i] ^= 0x55;
            for (byte[] bytes : new byte[][]{changed, Arrays.copyOf(patch, i)}) {
                try {
                    // A changed byte of the gzip header or the checksum at the end can still give the right file.
                    if (patch(oldScreens().getBytes(), bytes, 1727).equals(HASH_OF_NEW_SCREENS)) {
                        assertTrue("byte " + i, result().length == 1727);
                    }
                } catch (IOException expected) {
                    // Nothing else may leave the patcher.
                }
            }
        }
    }

    @Test
    public void aPatchWithTooManyStepsIsRefused() throws IOException {
        byte[] emptySteps = new byte[24 * (BundlePatcher.MAX_STEPS - 1)];

        patch("old".getBytes(), new TestPatch(3).bytes(emptySteps).step(3, "", 0).gzip(), 3);
        assertEquals("old", new String(result()));

        assertRefused("one more", "damaged", new TestPatch(3).bytes(emptySteps).step(0, "", 0).step(3, "", 0), 3);
    }

    @Test
    public void theWorkStopsAtTheEndOfItsTime() throws IOException {
        mEndNanos = System.nanoTime();

        assertRefused("no time left", "too long", new TestPatch(3).step(3, "", 0), 3);
    }

    @Test
    public void onlyOneGzipFileWithAPlainHeaderIsRead() throws IOException {
        byte[] patch = new TestPatch(3).step(3, "", 0).gzip();
        patch("old".getBytes(), patch, 3);
        byte[] withName = patch.clone();
        withName[3] = 8;

        for (byte[] wrong : new byte[][]{join(patch, patch), join(new TestPatch("", 0).gzip(), patch), join(patch, new byte[1]), withName}) {
            assertThrows(IOException.class, () -> patch("old".getBytes(), wrong, 3));
        }
        assertRefused("more than the new file", "damaged", new TestPatch(3).step(3, "", 0).bytes(new byte[1]), 3);
    }

    @Test
    public void aMissingOldFileIsAnError() {
        assertThrows(FileNotFoundException.class, () -> BundlePatcher.patch(new File(files.getRoot(), "missing"),
                new File(files.getRoot(), "missing"), new File(files.getRoot(), "new"), 3, inOneMinute()));
    }

    // The reason too, because most wrong patches would also end too early.
    private void assertRefused(String name, String reason, TestPatch patch, long newSize) throws IOException {
        byte[] bytes = patch.gzip();
        IOException error = assertThrows(name, CodePushBundlePatch.PatchException.class, () -> patch("old".getBytes(), bytes, newSize));
        assertTrue(name + ": " + error.getMessage(), error.getMessage().contains(reason));
    }

    private String patch(byte[] old, byte[] patch, long newSize) throws IOException {
        File oldFile = new File(files.getRoot(), "old");
        File patchFile = new File(files.getRoot(), "patch");
        Files.write(oldFile.toPath(), old);
        Files.write(patchFile.toPath(), patch);
        return BundlePatcher.patch(oldFile, patchFile, new File(files.getRoot(), "new"), newSize, mEndNanos);
    }

    private static long inOneMinute() {
        return System.nanoTime() + 60_000_000_000L;
    }

    private static byte[] join(byte[] first, byte[] second) {
        byte[] both = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, both, first.length, second.length);
        return both;
    }

    private byte[] result() throws IOException {
        return Files.readAllBytes(new File(files.getRoot(), "new").toPath());
    }
}
