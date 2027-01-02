package com.microsoft.codepush.react;

import android.content.Context;
import android.content.SharedPreferences;

import com.facebook.react.bridge.ReactApplicationContext;
import com.facebook.react.common.JavascriptException;
import com.facebook.react.defaults.DefaultReactHostDelegate;

import org.json.JSONException;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.util.Iterator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import kotlin.Unit;
import kotlin.jvm.functions.Function1;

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
    // Before the message is searched, because the app waits for that. The same on iOS.
    private static final int MAX_SEARCHED_LENGTH = 20000;
    private static final int MAX_CAUSES = 10;
    // The app must end even if the disk does not answer.
    private static final long MAX_SAVE_MILLIS = 1000;

    // What JSStackTrace of React Native writes between the message and the stack.
    private static final String STACK_MARK = ", stack:\n";
    private static final Pattern NAME = Pattern.compile("^([A-Z][A-Za-z0-9_$]*): ");
    private static final Pattern FRAME = Pattern.compile("(.*)@(?:([^@:]*\\.js):)?(-?\\d+)(?::(-?\\d+))?");

    private static final Object sLock = new Object();
    // An error can come through React Native and then as an uncaught one. The app must not wait twice for the disk.
    private static volatile JavascriptException sLastError = null;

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

    // On the New Architecture React Native calls its host for an error while the bundle loads, and the process ends
    // before a handler for uncaught errors runs. No public API comes before that, so our step goes in front of the
    // private handler of the default delegate. The modules are created before the bundle loads. The delegate itself
    // stays in its place, because the restart into an update sets the bundle loader on it. An Expo app has another
    // delegate, and an app can write its own: nothing changes there, and the report has only the reason.
    void observeLoading(ReactApplicationContext reactContext, SettingsManager settingsManager) {
        if (!mIsOn) {
            return;
        }

        try {
            if (!reactContext.isBridgeless()) {
                return;
            }
            // The second names are the ones of older versions of React Native.
            Object host = CodePushNativeModule.findField(reactContext.getClass(), "reactHost", "mReactHost").get(reactContext);
            Object delegate = CodePushNativeModule.findField(host.getClass(), "reactHostDelegate", "mReactHostDelegate").get(host);
            // The field of another delegate can take something else than an error.
            if (!(delegate instanceof DefaultReactHostDelegate)) {
                CodePushUtils.log("An error while the bundle loads cannot be saved with " + delegate.getClass().getName() + ".");
                return;
            }
            Field handlerField = CodePushNativeModule.findField(DefaultReactHostDelegate.class, "exceptionHandler", "exceptionHandler");
            Object handlerBefore = handlerField.get(delegate);
            // React Native creates the modules again for each restart.
            if (handlerBefore != null && !(handlerBefore instanceof LoadingObserver)) {
                handlerField.set(delegate, new LoadingObserver(this, settingsManager, (Function1<?, ?>) handlerBefore));
            }
        } catch (Throwable e) {
            CodePushUtils.log("An error while the bundle loads cannot be saved with this version of React Native. " + e);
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
            mErrors.saveBeforeTheEnd(error, mSettingsManager);
            mHandlerBefore.uncaughtException(thread, error);
        }
    }

    private static class LoadingObserver implements Function1<Exception, Unit> {
        private final UpdateErrors mErrors;
        private final SettingsManager mSettingsManager;
        private final Function1<Exception, Unit> mHandlerBefore;

        @SuppressWarnings("unchecked")
        LoadingObserver(UpdateErrors errors, SettingsManager settingsManager, Function1<?, ?> handlerBefore) {
            mErrors = errors;
            mSettingsManager = settingsManager;
            mHandlerBefore = (Function1<Exception, Unit>) handlerBefore;
        }

        @Override
        public Unit invoke(Exception error) {
            mErrors.saveBeforeTheEnd(error, mSettingsManager);
            return mHandlerBefore.invoke(error);
        }
    }

    // Never throws and never waits for long. The error of the app is the one that counts.
    private void saveBeforeTheEnd(Throwable error, final SettingsManager settingsManager) {
        try {
            JavascriptException javaScriptError = getJavaScriptError(error);
            if (javaScriptError == null || javaScriptError == sLastError) {
                return;
            }
            sLastError = javaScriptError;
            final String message = String.valueOf(javaScriptError.getMessage());

            Thread saving = new Thread("CodePushSaveError") {
                @Override
                public void run() {
                    try {
                        String packageHash = CodePush.getHashOfLoadingUpdate(settingsManager);
                        if (packageHash != null) {
                            save(packageHash, message, CodePush.getRunningBundleFileName());
                        }
                    } catch (Throwable ownError) {
                        CodePushUtils.log("The error of the update could not be saved: " + ownError);
                    }
                }
            };
            saving.setDaemon(true);
            saving.start();
            // An interrupted thread would not wait. The handlers of the app must still see that it was interrupted.
            boolean isInterrupted = Thread.interrupted();
            try {
                saving.join(MAX_SAVE_MILLIS);
            } catch (InterruptedException e) {
                isInterrupted = true;
            }
            if (isInterrupted) {
                Thread.currentThread().interrupt();
            }
        } catch (Throwable ownError) {
            // Also an OutOfMemoryError.
        }
    }

    // Null when it is not an error of JavaScript.
    private static JavascriptException getJavaScriptError(Throwable error) {
        for (int i = 0; i < MAX_CAUSES && error != null; i++) {
            if (error instanceof JavascriptException) {
                return (JavascriptException) error;
            }
            error = error.getCause();
        }
        return null;
    }

    private void save(String packageHash, String text, String bundleFileName) throws JSONException {
        if (getAll().has(packageHash)) {
            return;
        }

        // Before the lock, because the main thread needs the lock too.
        JSONObject error = parse(text, bundleFileName);
        synchronized (sLock) {
            JSONObject errors = getAll();
            if (!errors.has(packageHash)) {
                errors.put(packageHash, error);
                saveAll(errors);
            }
        }
    }

    private static JSONObject parse(String text, String bundleFileName) throws JSONException {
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
        error.put(MESSAGE_KEY, cut(withoutFolders(message), MAX_MESSAGE_LENGTH));
        // What is not known is left out.
        if (!stack.isEmpty()) {
            error.put(STACK_KEY, cut(formatStack(stack, bundleFileName), MAX_STACK_LENGTH));
        }
        error.put(TIME_KEY, System.currentTimeMillis());
        return error;
    }

    // On some paths React Native names the bundle with its folder. This removes what the pattern
    // (file://)?/[^\n():]*/(?=[^/\n():]*bundle) finds, as on iOS. But it reads each part of the text only once: with the
    // pattern, the time grows with the square of the number of slashes.
    static String withoutFolders(String text) {
        StringBuilder result = new StringBuilder(text.length());
        int start = 0;
        while (start < text.length()) {
            int end = start;
            while (end < text.length() && "\n():".indexOf(text.charAt(end)) < 0) {
                end++;
            }
            end = Math.min(end + 1, text.length());
            String part = text.substring(start, end);
            start = end;

            int firstSlash = part.indexOf('/');
            int bundle = part.lastIndexOf("bundle");
            int lastSlash = bundle < 0 ? -1 : part.lastIndexOf('/', bundle);
            if (lastSlash <= firstSlash) {
                result.append(part);
                continue;
            }

            int prefix = result.length() - "file:".length();
            if (part.startsWith("///") && lastSlash > 2 && prefix >= 0 && result.indexOf("file:", prefix) == prefix) {
                result.setLength(prefix);
            }
            result.append(part, 0, firstSlash).append(part, lastSlash + 1, part.length());
        }
        return result.toString();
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
