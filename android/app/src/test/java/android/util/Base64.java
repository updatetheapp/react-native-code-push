package android.util;

import com.microsoft.codepush.react.SignatureCheckTest;

/** The stub of the Android SDK returns null in unit tests, and then no public key can be read. */
public class Base64 {
    public static final int DEFAULT = 0;
    public static final int URL_SAFE = 8;

    public static byte[] decode(byte[] input, int flags) {
        if (flags == URL_SAFE) {
            // Android skips all other characters.
            return java.util.Base64.getUrlDecoder().decode(new String(input).replaceAll("[^A-Za-z0-9_-]", ""));
        }
        SignatureCheckTest.duringTheCheck.run();
        return java.util.Base64.getMimeDecoder().decode(input);
    }
}
