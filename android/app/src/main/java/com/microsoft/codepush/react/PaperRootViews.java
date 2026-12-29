package com.microsoft.codepush.react;

import android.view.View;
import android.view.ViewGroup;

import com.facebook.react.uimanager.ReactRoot;
import com.facebook.react.uimanager.common.UIManagerType;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;

// React Native 0.77 to 0.81 has versions that do not remove the old views of the Old Architecture at a reload.
// The new screen then does not appear. Later versions remove them, and there this changes nothing.
class PaperRootViews {
    @SuppressWarnings("unchecked")
    static void clear(Object instanceManager) {
        try {
            Field field = instanceManager.getClass().getDeclaredField("mAttachedReactRoots");
            field.setAccessible(true);
            for (ReactRoot root : new ArrayList<>((Collection<ReactRoot>) field.get(instanceManager))) {
                if (root.getUIManagerType() != UIManagerType.FABRIC) {
                    ViewGroup view = root.getRootViewGroup();
                    view.removeAllViews();
                    view.setId(View.NO_ID);
                }
            }
        } catch (Exception e) {
            // The restart goes on as it did without this.
            CodePushUtils.log("Unable to clear the root views. " + e);
        }
    }
}
