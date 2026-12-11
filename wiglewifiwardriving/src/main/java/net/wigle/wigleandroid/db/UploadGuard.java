package net.wigle.wigleandroid.db;

import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;

import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Keeps uploads and database clears from overlapping: an upload's markers are only meaningful for the
 * location table they were read from. Imports hold it too, so a clear can't leave half of one behind.
 * NB: static, since an upload can outlive the activity and {@link DatabaseHelper} it started with.
 * MainActivity's "transferring" flag won't do: it's reset before the server responds.
 */
public final class UploadGuard {
    private static final int ALL_PERMITS = Integer.MAX_VALUE;
    // each upload holds one permit; a clear needs all of them
    private static final Semaphore PERMITS = new Semaphore(ALL_PERMITS);
    private static final MutableLiveData<Boolean> CHANGES = new MutableLiveData<>(false);

    private UploadGuard() {
    }

    /** marks one upload as in flight until closed. Safe to close repeatedly, from any thread. */
    public static final class Hold implements AutoCloseable {
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private Hold() {
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                PERMITS.release();
                CHANGES.postValue(isUploadInFlight());
            }
        }
    }

    /** start an upload (or import), waiting out any clear that's already running */
    public static Hold beginUpload() throws InterruptedException {
        PERMITS.acquire();
        CHANGES.postValue(true);
        return new Hold();
    }

    public static boolean isUploadInFlight() {
        return PERMITS.availablePermits() < ALL_PERMITS;
    }

    /**
     * notifies when uploads start and finish. Observers should check {@link #isUploadInFlight()} rather
     * than trust the value, since posts from different threads can arrive out of order.
     */
    public static LiveData<Boolean> changes() {
        return CHANGES;
    }

    /** @return false if an upload is in flight; if true, caller must call {@link #endClear()} */
    static boolean tryBeginClear() {
        return PERMITS.tryAcquire(ALL_PERMITS);
    }

    static void endClear() {
        PERMITS.release(ALL_PERMITS);
    }
}
