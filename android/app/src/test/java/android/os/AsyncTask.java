package android.os;

import java.util.concurrent.Executor;

// The class of the Android test stubs does nothing. This one runs the work at once, on the thread of the test.
public abstract class AsyncTask<Params, Progress, Result> {
    public static final Executor THREAD_POOL_EXECUTOR = Runnable::run;

    protected abstract Result doInBackground(Params... params);

    @SafeVarargs
    public final AsyncTask<Params, Progress, Result> executeOnExecutor(Executor executor, Params... params) {
        executor.execute(() -> doInBackground(params));
        return this;
    }
}
