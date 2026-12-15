package net.wigle.wigleandroid.db;

import androidx.annotation.Nullable;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs heavy database work one job at a time: a second job is refused, not queued. Besides sparing the
 * database, this keeps uploads' markers valid (no clear midway) and stops two uploads sending the same rows.
 * NB: static, since an upload can outlive the activity and {@link DatabaseHelper} it started with.
 */
public final class DbSemaphore {
    public enum Kind { UPLOAD, IMPORT, EXPORT, BACKUP, CLEAR, MIGRATION }

    private static final MutableLiveData<Kind> RUNNING = new MutableLiveData<>(null);
    private static Kind current = null;

    private DbSemaphore() {
    }

    /** frees the slot when closed. Safe to close repeatedly, from any thread. */
    public static final class Hold implements AutoCloseable {
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private Hold() {
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                synchronized (DbSemaphore.class) {
                    current = null;
                    RUNNING.postValue(null);
                }
            }
        }
    }

    /** @return a hold the caller must close, or null if another job is running */
    @Nullable
    public static synchronized Hold tryBegin(final Kind kind) {
        if (current != null) {
            return null;
        }
        current = kind;
        // ALIBI: posted under the lock, so the last value delivered is the current one
        RUNNING.postValue(kind);
        return new Hold();
    }

    /** @return the job running now, or null when idle */
    @Nullable
    public static synchronized Kind current() {
        return current;
    }

    public static boolean isBusy() {
        return current() != null;
    }

    /** the job running, or null when idle, delivered on the main thread: for enabling buttons */
    public static LiveData<Kind> running() {
        return RUNNING;
    }
}
