package android.util;

/** The stub of the Android SDK returns null in unit tests, and then no public key can be read. */
public class Base64 {
    public static final int DEFAULT = 0;

    public static byte[] decode(byte[] input, int flags) {
        return java.util.Base64.getMimeDecoder().decode(input);
    }
}
