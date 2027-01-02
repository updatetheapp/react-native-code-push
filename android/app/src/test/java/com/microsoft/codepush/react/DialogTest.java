package com.microsoft.codepush.react;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import android.app.Activity;
import android.content.DialogInterface;
import android.os.Handler;

import com.facebook.react.bridge.Callback;

import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class DialogTest {
    private static class FakeActivity extends Activity {
        boolean isGone = false;

        @Override
        public boolean isDestroyed() {
            return isGone;
        }

        @Override
        public boolean isFinishing() {
            return false;
        }
    }

    private FakeActivity activity = null;
    private final List<Activity> shownOn = new ArrayList<>();
    private final List<Object> answers = new ArrayList<>();
    private DialogInterface.OnClickListener buttons;
    private final FakeReactContext context = new FakeReactContext(new FakeAppContext(new File("."))) {
        @Override
        public Activity getCurrentActivity() {
            return activity;
        }
    };
    private final CodePushDialog module = new CodePushDialog(context) {
        @Override
        void show(Activity activity, String title, String message, String button1Text, String button2Text,
                  DialogInterface.OnClickListener clickListener) {
            shownOn.add(activity);
            buttons = clickListener;
        }
    };

    @Before
    public void openTheApp() {
        Handler.posts.clear();
        activity = new FakeActivity();
    }

    @Test
    public void theNextActivityShowsTheDialogAgain() {
        FakeActivity first = activity;
        showDialog();
        first.isGone = true;
        FakeActivity second = activity = new FakeActivity();
        context.listener.onHostResume();
        second.isGone = true;
        FakeActivity third = activity = new FakeActivity();
        context.listener.onHostResume();

        click(DialogInterface.BUTTON_POSITIVE);

        assertEquals(Arrays.asList(first, second, third), shownOn);
        assertEquals(Collections.singletonList(0), answers);
        assertNull("The dialog does not come again", context.listener);
    }

    @Test
    public void theDialogIsThereOnlyOnce() {
        showDialog();
        context.listener.onHostPause();
        context.listener.onHostResume();
        // Another activity of the app, over the one with the dialog.
        activity = new FakeActivity();
        context.listener.onHostResume();

        assertEquals(1, shownOn.size());
    }

    @Test
    public void theAnswerComesOnlyOnce() {
        showDialog();

        click(DialogInterface.BUTTON_NEGATIVE);
        click(DialogInterface.BUTTON_POSITIVE);

        assertEquals(Collections.singletonList(1), answers);
    }

    @Test
    public void inTheBackgroundTheDialogWaitsForTheActivity() {
        activity = null;
        showDialog();
        assertEquals(Collections.emptyList(), shownOn);

        activity = new FakeActivity();
        context.listener.onHostResume();

        assertEquals(Collections.singletonList(activity), shownOn);
    }

    private void showDialog() {
        Callback callback = args -> answers.add(args[0]);
        module.showDialog("title", "message", "Install", "Ignore", callback, null);
        Handler.runMainThread();
    }

    private void click(int button) {
        DialogInterface dialog = (DialogInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{DialogInterface.class}, (proxy, method, args) -> null);
        buttons.onClick(dialog, button);
    }
}
