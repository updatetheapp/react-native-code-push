package com.microsoft.codepush.react;

public class CodePushInvalidUpdateException extends RuntimeException {
    // Saved with the failed update and sent with its report, so the values must stay as they are.
    static final String SIGNATURE_MISSING = "signature_missing";
    static final String SIGNATURE_WRONG = "signature_wrong";
    static final String HASH_WRONG = "hash_wrong";
    // Content that no update can have: a zip without a bundle, or a file name that is not allowed.
    static final String NOT_A_PACKAGE = "not_a_package";

    private final String mReason;

    public CodePushInvalidUpdateException(String message) {
        this(message, NOT_A_PACKAGE);
    }

    CodePushInvalidUpdateException(String message, String reason) {
        super(message);
        mReason = reason;
    }

    String getReason() {
        return mReason;
    }
}
