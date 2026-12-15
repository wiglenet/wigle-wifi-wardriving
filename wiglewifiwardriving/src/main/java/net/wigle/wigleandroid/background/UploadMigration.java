package net.wigle.wigleandroid.background;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;

import net.wigle.wigleandroid.ListFragment;
import net.wigle.wigleandroid.TokenAccess;
import net.wigle.wigleandroid.db.DBException;
import net.wigle.wigleandroid.db.DatabaseHelper;
import net.wigle.wigleandroid.db.DbSemaphore;
import net.wigle.wigleandroid.model.Upload;
import net.wigle.wigleandroid.model.api.UploadsResponse;
import net.wigle.wigleandroid.net.AuthenticatedRequestCompletedListener;
import net.wigle.wigleandroid.net.WiGLEApiManager;
import net.wigle.wigleandroid.util.FileUtility;
import net.wigle.wigleandroid.util.Logging;
import net.wigle.wigleandroid.util.PreferenceKeys;

import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One-time move from tracking uploads by CSV.gz file presence to the upload table. Walks the user's
 * uploads on the server, matching each to its local files, then records the matches in one write.
 * The walk can take minutes for a long history, so {@link DbSemaphore} is only held for the write;
 * a clear during the walk is detected and the write skipped. Files are kept unless
 * {@link #DELETE_MIGRATED_FILES} is set, in which case each goes once its row is confirmed; files the
 * server doesn't list (exports, uploads that never arrived) are always left alone.
 * Retried on the next start until a walk finishes cleanly.
 */
public final class UploadMigration {
    private static final int PAGE_SIZE = 100;
    /** free the space used by migrated files. Off: they're still what the uploads list exports on tap. */
    private static final boolean DELETE_MIGRATED_FILES = false;
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);

    private final Context context;
    private final SharedPreferences prefs;
    private final DatabaseHelper dbHelper;
    private final WiGLEApiManager apiManager;

    // files present at the start, by name. Later arrivals aren't ours to migrate.
    private final Map<String, File> files = new HashMap<>();
    private final Set<String> pendingFiles = new HashSet<>();
    private final Set<String> seenTransIds = new HashSet<>();
    // matched during the walk, recorded at the end
    private final Map<String, Boolean> localOriginByTransId = new HashMap<>();
    private final Map<String, List<String>> fileNamesByTransId = new HashMap<>();
    private int clearCountAtStart;
    private boolean anyFailed = false;
    private DbSemaphore.Hold hold;

    private UploadMigration(final Context context, final SharedPreferences prefs,
                            final DatabaseHelper dbHelper, final WiGLEApiManager apiManager) {
        this.context = context.getApplicationContext();
        this.prefs = prefs;
        this.dbHelper = dbHelper;
        this.apiManager = apiManager;
    }

    /** start the migration in the background if it's still needed and possible */
    public static void startIfNeeded(final Context context, final SharedPreferences prefs,
                                     final DatabaseHelper dbHelper, final WiGLEApiManager apiManager) {
        if (dbHelper == null || apiManager == null
                || prefs.getBoolean(PreferenceKeys.PREF_UPLOADS_MIGRATED, false)
                || !RUNNING.compareAndSet(false, true)) {
            return;
        }
        final UploadMigration migration = new UploadMigration(context, prefs, dbHelper, apiManager);
        new Thread(migration::begin, "upload-migration").start();
    }

    private void begin() {
        try {
            for (final File file : FileUtility.getCsvUploadsAndDownloads(context)) {
                files.put(file.getName(), file);
            }
            if (files.isEmpty()) {
                Logging.info("upload migration: no files to migrate");
                finish(true);
                return;
            }
            if (prefs.getBoolean(PreferenceKeys.PREF_BE_ANONYMOUS, false) || !TokenAccess.hasApiToken(prefs)) {
                Logging.info("upload migration: no login, deferring");
                finish(false);
                return;
            }
            // ALIBI: a clear during the walk would make the rows we add wrong
            clearCountAtStart = DatabaseHelper.getClearCount();
            pendingFiles.addAll(files.keySet());
            Logging.info("upload migration: starting with " + files.size() + " files");
            fetchPage(0);
        } catch (final Exception ex) {
            Logging.error("upload migration failed to start: " + ex, ex);
            finish(false);
        }
    }

    private void fetchPage(final int page) {
        final long pageStart = (long) page * PAGE_SIZE;
        apiManager.getUploads(pageStart, pageStart + PAGE_SIZE,
                new AuthenticatedRequestCompletedListener<UploadsResponse, JSONObject>() {
            @Override
            public void onTaskCompleted() {
            }

            @Override
            public void onTaskSucceeded(final UploadsResponse response) {
                // called off the main thread
                try {
                    if (response == null || response.getResults() == null) {
                        Logging.error("upload migration: unusable response for page " + page);
                        finish(false);
                    } else {
                        final boolean more = collectPage(response.getResults());
                        Logging.info("upload migration: page " + page + ", " + localOriginByTransId.size()
                                + " uploads matched, " + pendingFiles.size() + " files unmatched");
                        if (more && !pendingFiles.isEmpty()) {
                            fetchPage(page + 1);
                        } else {
                            Logging.info("upload migration: walk done, " + pendingFiles.size()
                                    + " files not migrated");
                            recordMatches();
                        }
                    }
                } catch (final Exception ex) {
                    Logging.error("upload migration failed on page " + page + ": " + ex, ex);
                    finish(false);
                }
            }

            @Override
            public void onTaskFailed(final int status, final JSONObject error) {
                Logging.error("upload migration: failed to get page " + page + " status: " + status);
                finish(false);
            }

            @Override
            public void onAuthenticationRequired() {
                Logging.info("upload migration: login not accepted, deferring");
                finish(false);
            }
        });
    }

    /**
     * match a page of the server's uploads to local files
     * @return true if there may be more pages
     */
    private boolean collectPage(final List<Upload> uploads) {
        boolean anyNew = false;
        for (final Upload upload : uploads) {
            final String transId = upload.getTransid();
            // ALIBI: a page with nothing new means we're off the end, even if the server repeats itself
            if (transId == null || !seenTransIds.add(transId)) {
                continue;
            }
            anyNew = true;
            if (Upload.Status.FAILED.equals(upload.getStatus())) {
                // the local file may be the only usable copy
                continue;
            }
            final List<String> matches = new ArrayList<>();
            boolean localOrigin = false;
            for (final String name : files.keySet()) {
                if (isUploadedFile(upload, name)) {
                    localOrigin = true;
                    matches.add(name);
                } else if (name.equals(transId + FileUtility.CSV_GZ_EXT)) {
                    matches.add(name);
                }
            }
            if (!matches.isEmpty()) {
                localOriginByTransId.put(transId, localOrigin);
                fileNamesByTransId.put(transId, matches);
                // tentatively: only so the walk can stop once everything's matched
                pendingFiles.removeAll(matches);
            }
        }
        return anyNew;
    }

    /** record everything the walk matched, in one short hold on the database */
    private void recordMatches() throws DBException {
        if (localOriginByTransId.isEmpty()) {
            finish(!anyFailed);
            return;
        }
        hold = DbSemaphore.tryBegin(DbSemaphore.Kind.MIGRATION);
        if (hold == null) {
            Logging.info("upload migration: " + DbSemaphore.current() + " running, deferring");
            finish(false);
            return;
        }
        if (DatabaseHelper.getClearCount() != clearCountAtStart) {
            Logging.info("upload migration: database cleared during the walk, deferring");
            finish(false);
            return;
        }
        final Set<String> recorded = currentDbHelper().recordMigratedUploads(localOriginByTransId);

        // a file can belong to several transids; it's only migrated once they all have rows
        final Set<String> migrated = new HashSet<>();
        final Set<String> keep = new HashSet<>();
        for (final Map.Entry<String, List<String>> entry : fileNamesByTransId.entrySet()) {
            if (recorded.contains(entry.getKey())) {
                migrated.addAll(entry.getValue());
            } else {
                Logging.error("upload migration: no row for " + entry.getKey() + ", keeping its files");
                anyFailed = true;
                keep.addAll(entry.getValue());
            }
        }
        migrated.removeAll(keep);
        Logging.info("upload migration: recorded " + recorded.size() + " uploads");
        if (DELETE_MIGRATED_FILES) {
            for (final String name : migrated) {
                final File file = files.get(name);
                if (file != null && !file.delete() && file.exists()) {
                    Logging.error("upload migration: unable to delete " + name);
                    anyFailed = true;
                }
            }
        }
        finish(!anyFailed);
    }

    /** the helper is replaced if the activity is recreated during the walk, shutting down the one we started with */
    private DatabaseHelper currentDbHelper() {
        final DatabaseHelper current = ListFragment.lameStatic == null ? null : ListFragment.lameStatic.dbHelper;
        return current != null && !current.isShutdown() ? current : dbHelper;
    }

    /** the server's name for an upload is our file name, less ".gz", with a prefix */
    private static boolean isUploadedFile(@NonNull final Upload upload, @NonNull final String name) {
        return upload.getFileName() != null && name.startsWith(FileUtility.WIWI_PREFIX)
                && (upload.getFileName() + FileUtility.GZ_EXT).contains(name);
    }

    private void finish(final boolean complete) {
        if (complete) {
            prefs.edit().putBoolean(PreferenceKeys.PREF_UPLOADS_MIGRATED, true).apply();
        }
        if (hold != null) {
            hold.close();
        }
        RUNNING.set(false);
    }
}
