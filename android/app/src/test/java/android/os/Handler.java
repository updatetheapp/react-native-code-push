package android.os;

import java.util.ArrayList;
import java.util.List;

// The class of the Android test stubs does nothing. This one remembers the delays, and runs
// the posted code only when the test says so.
public class Handler {
    public static final List<Long> delays = new ArrayList<>();
    public static final List<Runnable> posts = new ArrayList<>();
    public static Runnable lastRunnable = null;

    public static void runMainThread() {
        while (!posts.isEmpty()) {
            posts.remove(0).run();
        }
    }

    public Handler(Looper looper) {
    }

    public final boolean post(Runnable runnable) {
        return posts.add(runnable);
    }

    public final boolean postDelayed(Runnable runnable, long delayMillis) {
        lastRunnable = runnable;
        return delays.add(delayMillis);
    }

    public final void removeCallbacks(Runnable runnable) {
    }
}
