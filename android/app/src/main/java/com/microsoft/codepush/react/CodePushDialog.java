package com.microsoft.codepush.react;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;

import com.facebook.react.bridge.Callback;
import com.facebook.react.bridge.LifecycleEventListener;
import com.facebook.react.bridge.ReactApplicationContext;
import com.facebook.react.bridge.ReactContextBaseJavaModule;
import com.facebook.react.bridge.ReactMethod;

public class CodePushDialog extends ReactContextBaseJavaModule{

    public CodePushDialog(ReactApplicationContext reactContext) {
        super(reactContext);
    }

    @ReactMethod
    public void showDialog(final String title, final String message, final String button1Text,
                           final String button2Text, final Callback successCallback, Callback errorCallback) {
        // The events of the activity come on the main thread too.
        new Handler(Looper.getMainLooper()).post(() -> {
            Question question = new Question(title, message, button1Text, button2Text, successCallback);
            getReactApplicationContext().addLifecycleEventListener(question);
            question.showIfNeeded();
        });
    }

    // Stays until the user answers. Android closes the dialog together with its activity and tells nobody, for
    // example after a change of the font size. Without an answer sync() never ends, so the next activity shows
    // the dialog again. This is also the way when there is no activity yet, because the app is in the background.
    private class Question implements LifecycleEventListener {
        private final String mTitle;
        private final String mMessage;
        private final String mButton1Text;
        private final String mButton2Text;
        private final Callback mCallback;
        private Activity mActivity = null;
        private boolean mIsAnswered = false;

        Question(String title, String message, String button1Text, String button2Text, Callback callback) {
            mTitle = title;
            mMessage = message;
            mButton1Text = button1Text;
            mButton2Text = button2Text;
            mCallback = callback;
        }

        void showIfNeeded() {
            Activity activity = getReactApplicationContext().getCurrentActivity();
            boolean isShown = mActivity != null && !mActivity.isFinishing() && !mActivity.isDestroyed();
            if (mIsAnswered || isShown || activity == null || activity.isFinishing()) {
                return;
            }

            try {
                show(activity, mTitle, mMessage, mButton1Text, mButton2Text, this::onClick);
                mActivity = activity;
            } catch (WindowManager.BadTokenException e) {
                // The activity ends right now. The next one shows the dialog.
                CodePushUtils.log(e);
            }
        }

        private void onClick(DialogInterface dialog, int which) {
            if (mIsAnswered) {
                return;
            }
            mIsAnswered = true;
            getReactApplicationContext().removeLifecycleEventListener(this);
            try {
                dialog.cancel();
                mCallback.invoke(which == DialogInterface.BUTTON_POSITIVE ? 0 : 1);
            } catch (Throwable e) {
                CodePushUtils.log(e);
            }
        }

        @Override
        public void onHostResume() {
            showIfNeeded();
        }

        @Override
        public void onHostPause() {
        }

        @Override
        public void onHostDestroy() {
        }
    }

    // Not private, because a test has no window.
    void show(Activity activity, String title, String message, String button1Text, String button2Text,
              DialogInterface.OnClickListener clickListener) {
        AlertDialog.Builder builder = new AlertDialog.Builder(activity);

        builder.setCancelable(false);

        if (title != null) {
            builder.setTitle(title);
        }

        if (message != null) {
            builder.setMessage(message);
        }

        if (button1Text != null) {
            builder.setPositiveButton(button1Text, clickListener);
        }

        if (button2Text != null) {
            builder.setNegativeButton(button2Text, clickListener);
        }

        AlertDialog dialog = builder.create();
        dialog.show();
    }

    @Override
    public String getName() {
        return "CodePushDialog";
    }
}
