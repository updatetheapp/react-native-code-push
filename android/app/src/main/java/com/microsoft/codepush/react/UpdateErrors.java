package com.microsoft.codepush.react;

import android.content.Context;
import android.content.SharedPreferences;

import com.facebook.react.common.JavascriptException;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Iterator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * For the option CodePushReportErrors: the first fatal JavaScript error of each update that did not report ready.
 * The option is off by default, because the message of an error can hold data of the user.
 */
class UpdateErrors {
    // By package hash. The names of the fields are the same on iOS, and they go to the server.
    private static final String UPDATE_ERRORS_KEY = "CODE_PUSH_UPDATE_ERRORS";
    static final String NAME_KEY = "name";
    static final String MESSAGE_KEY = "message";
    static final String STACK_KEY = "stack";
    private static final String TIME_KEY = "time";

    private static final int MAX_MESSAGE_LENGTH = 500;
    private static final int MAX_STACK_LENGTH = 4000;
    private static final int MAX_STACK_FRAMES = 20;
    // Before the message is searched, because that takes long for a very long text.
    private static final int MAX_SEARCHED_LENGTH = 4000;
    private static final int MAX_CAUSES = 10;
    // The app must end even if the disk does not answer.
    private static final long MAX_SAVE_MILLIS = 1000;

    // What JSStackTrace of React Native writes between the message and the stack.
    private static final String STACK_MARK = ", stack:\n";
    private static final Pattern NAME = Pattern.compile("^([A-Z][A-Za-z0-9_$]*): ");
    private static final Pattern FRAME = Pattern.compile("(.*)@(?:([^@:]*\\.js):)?(-?\\d+)(?::(-?\\d+))?");
    private static final Pattern FOLDERS_OF_BUNDLE = Pattern.compile("(file://)?/[^\\n():]*/(?=[^/\\n():]*bundle)");

    private static final Object sLock = new Object();

    private final SharedPreferences mSettings;
    private final boolean mIsOn;

    UpdateErrors(Context context) {
        mSettings = context.getSharedPreferences(CodePushConstants.CODE_PUSH_PREFERENCES, 0);
        int option = context.getResources().getIdentifier("CodePushReportErrors", "string", context.getPackageName());
        mIsOn = option != 0 && "true".equalsIgnoreCase(context.getResources().getString(option));
    }

    boolean isOn() {
        return mIsOn;
    }

    // React Native throws a fatal JavaScript error as an exception that nobody catches. A handler that the app sets
    // later calls this one, as crash reporters do.
    void observe(SettingsManager settingsManager) {
        Thread.UncaughtExceptionHandler handlerBefore = Thread.getDefaultUncaughtExceptionHandler();
        // Without a handler there is nobody to hand the error on to.
        if (mIsOn && handlerBefore != null && !(handlerBefore instanceof Observer)) {
            Thread.setDefaultUncaughtExceptionHandler(new Observer(this, settingsManager, handlerBefore));
        }
    }

    private static class Observer implements Thread.UncaughtExceptionHandler {
        private final UpdateErrors mErrors;
        private final SettingsManager mSettingsManager;
        private final Thread.UncaughtExceptionHandler mHandlerBefore;

        Observer(UpdateErrors errors, SettingsManager settingsManager, Thread.UncaughtExceptionHandler handlerBefore) {
            mErrors = errors;
            mSettingsManager = settingsManager;
            mHandlerBefore = handlerBefore;
        }

        @Override
        public void uncaughtException(Thread thread, Throwable error) {
            try {
                String message = getJavaScriptMessage(error);
                if (message != null) {
                    save(message);
                }
            } catch (Throwable ownError) {
                // Also an OutOfMemoryError. The error of the app is the one that counts.
            }
            mHandlerBefore.uncaughtException(thread, error);
        }

        private void save(final String message) throws InterruptedException {
            Thread saving = new Thread("CodePushSaveError") {
                @Override
                public void run() {
                    try {
                        String packageHash = CodePush.getHashOfLoadingUpdate(mSettingsManager);
                        if (packageHash != null) {
                            mErrors.save(packageHash, message, CodePush.getRunningBundleFileName());
                        }
                    } catch (Throwable ownError) {
                        CodePushUtils.log("The error of the update could not be saved: " + ownError);
                    }
                }
            };
            saving.setDaemon(true);
            saving.start();
            saving.join(MAX_SAVE_MILLIS);
        }
    }

    // Null when it is not an error of JavaScript.
    private static String getJavaScriptMessage(Throwable error) {
        for (int i = 0; i < MAX_CAUSES && error != null; i++) {
            if (error instanceof JavascriptException) {
                return String.valueOf(error.getMessage());
            }
            error = error.getCause();
        }
        return null;
    }

    private void save(String packageHash, String text, String bundleFileName) throws JSONException {
        synchronized (sLock) {
            JSONObject errors = getAll();
            if (errors.has(packageHash)) {
                return;
            }

            // For example "[runtime not ready]: TypeError: x is not a function, stack:\nrender@1:2345\n".
            int stackMark = text.lastIndexOf(STACK_MARK);
            String message = stackMark < 0 ? text : text.substring(0, stackMark);
            String stack = stackMark < 0 ? "" : text.substring(stackMark + STACK_MARK.length());
            for (String prefix : new String[]{"Unhandled JS Exception: ", "[runtime not ready]: "}) {
                if (message.startsWith(prefix)) {
                    message = message.substring(prefix.length());
                }
            }
            message = cut(message, MAX_SEARCHED_LENGTH);
            String name = "Error";
            Matcher matcher = NAME.matcher(message);
            if (matcher.find()) {
                name = matcher.group(1);
                message = message.substring(matcher.end());
            }

            JSONObject error = new JSONObject();
            error.put(NAME_KEY, cut(name, MAX_MESSAGE_LENGTH));
            // On some paths React Native names the bundle with its folder.
            error.put(MESSAGE_KEY, cut(FOLDERS_OF_BUNDLE.matcher(message).replaceAll(""), MAX_MESSAGE_LENGTH));
            error.put(STACK_KEY, cut(formatStack(stack, bundleFileName), MAX_STACK_LENGTH));
            error.put(TIME_KEY, System.currentTimeMillis());
            errors.put(packageHash, error);
            saveAll(errors);
        }
    }

    // React Native writes "function@line:column", and -1 for an unknown line. It names the file only when that is not
    // the bundle. The report has "function@file:line:column", as on iOS.
    private static String formatStack(String stack, String bundleFileName) {
        StringBuilder lines = new StringBuilder();
        int start = 0;
        for (int i = 0; i < MAX_STACK_FRAMES && start < stack.length(); i++) {
            int end = stack.indexOf('\n', start);
            end = end < 0 ? stack.length() : end;
            String line = cut(stack.substring(start, end), MAX_STACK_LENGTH);
            start = end + 1;

            lines.append(i == 0 ? "" : "\n");
            Matcher frame = FRAME.matcher(line);
            if (!frame.matches()) {
                lines.append(line);
            } else if (frame.group(3).startsWith("-")) {
                lines.append(frame.group(1)).append("@::");
            } else {
                String file = frame.group(2) != null ? frame.group(2) : bundleFileName;
                String column = frame.group(4) != null ? frame.group(4) : "";
                lines.append(frame.group(1)).append("@").append(file).append(":").append(frame.group(3)).append(":").append(column);
            }
        }
        return lines.toString();
    }

    private static String cut(String text, int length) {
        if (text.length() <= length) {
            return text;
        }
        // Not in the middle of a character.
        return text.substring(0, Character.isHighSurrogate(text.charAt(length - 1)) ? length - 1 : length);
    }

    // Null when there is none.
    JSONObject get(String packageHash) {
        return mIsOn ? getAll().optJSONObject(packageHash) : null;
    }

    interface Filter {
        boolean accepts(String packageHash);
    }

    // Without the option nothing stays.
    void keepOnly(Filter filter) {
        if (mSettings.getString(UPDATE_ERRORS_KEY, null) == null) {
            return;
        }

        synchronized (sLock) {
            JSONObject errors = getAll();
            int count = errors.length();
            for (Iterator<String> hashes = errors.keys(); hashes.hasNext(); ) {
                String packageHash = hashes.next();
                if (!mIsOn || !filter.accepts(packageHash)) {
                    hashes.remove();
                }
            }
            if (errors.length() < count) {
                saveAll(errors);
            }
        }
    }

    private JSONObject getAll() {
        try {
            return new JSONObject(mSettings.getString(UPDATE_ERRORS_KEY, "{}"));
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    private void saveAll(JSONObject errors) {
        if (errors.length() == 0) {
            mSettings.edit().remove(UPDATE_ERRORS_KEY).commit();
        } else {
            mSettings.edit().putString(UPDATE_ERRORS_KEY, errors.toString()).commit();
        }
    }
}
