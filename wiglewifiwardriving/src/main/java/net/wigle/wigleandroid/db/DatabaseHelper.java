// -*- Mode: Java; tab-width: 2; indent-tabs-mode: nil; c-basic-offset: 2 -*-
// vim:ts=2:sw=2:tw=80:et

package net.wigle.wigleandroid.db;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static net.wigle.wigleandroid.MainActivity.ERROR_REPORT_DIALOG;
import static net.wigle.wigleandroid.util.Logging.info;
import static net.wigle.wigleandroid.listener.GNSSListener.MIN_ROUTE_LOCATION_DIFF_METERS;
import static net.wigle.wigleandroid.listener.GNSSListener.MIN_ROUTE_LOCATION_DIFF_TIME;
import static net.wigle.wigleandroid.listener.GNSSListener.MIN_ROUTE_LOCATION_PRECISION_METERS;
import static net.wigle.wigleandroid.util.FileUtility.SQL_EXT;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import net.wigle.wigleandroid.ErrorReportActivity;
import net.wigle.wigleandroid.MainActivity;
import net.wigle.wigleandroid.background.BackupRunnable;
import net.wigle.wigleandroid.model.ConcurrentLinkedHashMap;
import net.wigle.wigleandroid.model.LatLng;
import net.wigle.wigleandroid.model.Network;
import net.wigle.wigleandroid.model.NetworkType;
import net.wigle.wigleandroid.model.Pair;
import net.wigle.wigleandroid.util.FileUtility;
import net.wigle.wigleandroid.util.Logging;
import net.wigle.wigleandroid.util.PreferenceKeys;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.SharedPreferences.Editor;
import android.database.Cursor;
import android.database.CursorWrapper;
import android.database.SQLException;
import android.database.sqlite.SQLiteConstraintException;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteDatabaseLockedException;
import android.database.sqlite.SQLiteException;
import android.database.sqlite.SQLiteStatement;
import android.location.Location;
import android.net.wifi.ScanResult;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Message;
import android.os.OperationCanceledException;
import android.os.Process;

/**
 * our database helper, makes a great data meal.
 */
public final class DatabaseHelper extends Thread {
    // if in same spot, only log once an hour
    private static final long SMALL_LOC_DELAY = 1000L * 60L * 60L;
    // if change is less than these digits, don't bother
    private static final double SMALL_LATLON_CHANGE = 0.0001D;
    private static final double MEDIUM_LATLON_CHANGE = 0.001D;
    private static final double BIG_LATLON_CHANGE = 0.01D;
    private static final int LEVEL_CHANGE = 5;
    private static final String DATABASE_NAME = "wiglewifi"+SQL_EXT;
    private static final int DB_PRIORITY = Process.THREAD_PRIORITY_BACKGROUND;
    /** Native SQLITE_BUSY wait per statement (checkpoint, leaked connection, API≤29 SD). */
    private static final int BUSY_TIMEOUT_MS = 5000;
    /** Extra worker attempts after busy_timeout expires. */
    private static final int BUSY_RETRIES = 3;
    private static final Object TRANS_LOCK = new Object();

    private static final long QUEUE_CULL_TIMEOUT = 10000L;
    private long prevQueueCullTime = 0L;
    private long prevPendingQueueCullTime = 0L;

    private Location lastLoggedLocation;

    private SQLiteStatement insertNetwork;
    private SQLiteStatement insertLocationExternal;
    private SQLiteStatement updateNetwork;
    private SQLiteStatement updateNetworkMetadata;
    private SQLiteStatement updateNetworkType;
    private SQLiteStatement insertRoute;
    /** null if its tables couldn't be created */
    private volatile WifiScanWriter wifiScanWriter;

    public static final String NETWORK_TABLE = "network";
    private static final String NETWORK_CREATE =
            "create table " + NETWORK_TABLE + " ( "
                    + "bssid text primary key not null,"
                    + "ssid text not null,"
                    + "frequency int not null,"
                    + "capabilities text not null,"
                    + "lasttime long not null,"
                    + "lastlat double not null,"
                    + "lastlon double not null,"
                    + "type text not null default '" + NetworkType.WIFI.getCode() + "',"
                    + "bestlevel integer not null default 0,"
                    + "bestlat double not null default 0,"
                    + "bestlon double not null default 0,"
                    + "rcois text not null default '',"
                    + "mfgrid integer not null default 0,"
                    + "service text not null default ''"
                    + ")";

    public static final String LOCATION_TABLE = "location";
    private static final String LOCATION_CREATE =
            "create table " + LOCATION_TABLE + " ( "
                    + "_id integer primary key autoincrement,"
                    + "bssid text not null,"
                    + "level integer not null,"
                    + "lat double not null,"
                    + "lon double not null,"
                    + "altitude double not null,"
                    + "accuracy float not null,"
                    + "time long not null,"
                    + "external integer not null default 0,"
                    + "mfgrid integer not null default 0"
                    + ")";

    public static final String ROUTE_TABLE = "route";
    private static final String ROUTE_CREATE =
            "create table " + ROUTE_TABLE + " ( "
                    + "_id integer primary key autoincrement,"
                    + "run_id integer not null,"
                    + "wifi_visible integer not null default 0,"
                    + "cell_visible integer not null default 0,"
                    + "bt_visible integer not null default 0,"
                    + "lat double not null,"
                    + "lon double not null,"
                    + "altitude double not null,"
                    + "accuracy float not null,"
                    + "time long not null"
                    + ")";

    public static final String UPLOAD_TABLE = "upload";
    private static final String UPLOAD_CREATE =
            "create table " + UPLOAD_TABLE + " ( "
                    + "_id integer primary key autoincrement,"
                    + "wigle_trans_id text not null unique,"
                    + "local_origin integer not null default 0,"
                    + "import_state integer not null default 0," // 0 = absent, 1 = in progress, 2 = present
                    + "start_marker integer,"
                    + "end_marker integer"
                    + ")";
    // upload.import_state: whether the upload's observations are in the location table
    public static final int IMPORT_STATE_ABSENT = 0;
    public static final int IMPORT_STATE_IN_PROGRESS = 1;
    public static final int IMPORT_STATE_PRESENT = 2;

    private static final String LOCATION_DELETE = "drop table " + LOCATION_TABLE;
    private static final String NETWORK_DELETE = "drop table " + NETWORK_TABLE;
    private static final String ROUTE_DELETE = "drop table " + ROUTE_TABLE;
    private static final String UPLOAD_RESET = "update " + UPLOAD_TABLE
            + " set import_state = " + IMPORT_STATE_ABSENT + ", start_marker = null, end_marker = null";

    /**
     * keeps observation queries fast ({@code WHERE bssid = ? ORDER BY _id DESC}).
     * ALIBI: we can't guarantee safe execution on existing large databases; as a result, we can only apply on new/clear
     */
    private static final String LOCATION_BSSID_ID_INDEX_CREATE =
            "CREATE INDEX IF NOT EXISTS idx_location_bssid__id ON " + LOCATION_TABLE + "(bssid, _id)";

    /**
     * {@code DELETE FROM route WHERE run_id = ?} is otherwise a full table scan, and run 0 is
     * the visualization slot that can accumulate a long trail.
     */
    private static final String ROUTE_RUN_ID_INDEX_CREATE =
            "CREATE INDEX IF NOT EXISTS idx_route_run_id ON " + ROUTE_TABLE + "(run_id)";

    private static final String LOCATED_NETS_QUERY_STEM = " FROM " + DatabaseHelper.NETWORK_TABLE
        + " WHERE bestlat != 0.0 AND bestlon != 0.0 AND instr(bssid, '_') <= 0";

    public static final String SEARCH_NETWORKS = "SELECT bssid,lastlat,lastlon FROM " + NETWORK_TABLE + " WHERE 1=1 ";
    //TODO: should search use best[lat|lon] instead of last?

    private static final String LOCATED_WIFI_QUERY_STEM = " FROM " + DatabaseHelper.NETWORK_TABLE
            + " WHERE bestlat != 0.0 AND bestlon != 0.0 AND " + NetworkFilter.WIFI.getFilter()
            + " AND instr(bssid, '_') <= 0";
    //ALIBI: Sqlite types are dynamic, so usual warnings about doubles and zero == should be moot

    public static final String LOCATED_WIFI_NETS_QUERY = "SELECT bssid, bestlat, bestlon" +LOCATED_WIFI_QUERY_STEM;

    private static final String LOCATED_WIFI_COUNT_QUERY = "SELECT count(*)" +LOCATED_WIFI_QUERY_STEM;

    private static final String NETWORK_TOTALS_BY_KIND_QUERY =
            "SELECT "
                    + "COALESCE(SUM(CASE WHEN " + NetworkFilter.WIFI.getFilter() + " THEN 1 ELSE 0 END), 0),"
                    + "COALESCE(SUM(CASE WHEN " + NetworkFilter.BT.getFilter() + " THEN 1 ELSE 0 END), 0),"
                    + "COALESCE(SUM(CASE WHEN " + NetworkFilter.CELL.getFilter() + " THEN 1 ELSE 0 END), 0)"
                    + " FROM " + NETWORK_TABLE;

    private static final String ROUTE_COUNT_QUERY = "SELECT count(*) FROM "+ROUTE_TABLE+" WHERE run_id = ?";

    private static final String CLEAR_DEFAULT_ROUTE = "DELETE FROM "+ROUTE_TABLE+" WHERE run_id = 0";
    private static final String DELETE_ROUTE_BY_ID = "DELETE FROM "+ROUTE_TABLE+" WHERE run_id = ?";

    private SQLiteDatabase db;

    private static final int MAX_QUEUE = 512;
    private static final int MAX_EXTERNAL_QUEUE = MAX_QUEUE / 2; // under isFastMode's threshold
    private static final long EXTERNAL_QUEUE_WAIT_MS = 5L;
    private static final int MAX_DRAIN = 512; // seems to work fine slurping the whole darn thing
    private static final String ERROR = "error";
    private static final String EXCEPTION = "exception";
    private final Context context;
    private final ArrayBlockingQueue<DBUpdate> queue = new ArrayBlockingQueue<>(MAX_QUEUE);
    private final ArrayBlockingQueue<DBPending> pending = new ArrayBlockingQueue<>(MAX_QUEUE); // how to size this better?
    private final AtomicBoolean done = new AtomicBoolean(false);
    private final AtomicInteger openTrackedCursors = new AtomicInteger();
    /** Held for the whole close sequence so a second caller waits until the file is actually released. */
    private final Object closeLock = new Object();
    private volatile boolean fullyClosed = false;
    /** Cancels the worker's uninterruptible startup count on shutdown. */
    private final CancellationSignal shutdownSignal = new CancellationSignal();
    /** Native id of the running worker, or 0 when it is not running. */
    private volatile int workerTid = 0;
    /** Previous owner of the file; our worker closes it before touching the db. Worker thread only. */
    private DatabaseHelper predecessor;
    /**
     * Process-wide owner of the on-disk file. WAL cannot have two writers, so a new helper's
     * worker (the only writer) waits for the previous helper to finish closing. Held only
     * briefly: never close or join under this lock, the UI thread takes it.
     */
    private static final Object OWNER_LOCK = new Object();
    private static DatabaseHelper owner;
    private final AtomicLong networkCount = new AtomicLong();
    private final AtomicLong currentRoutePointCount = new AtomicLong();
    private final AtomicLong locationCount = new AtomicLong();
    private final AtomicLong newNetworkCount = new AtomicLong();
    private final AtomicLong newWifiCount = new AtomicLong();
    private final AtomicLong newCellCount = new AtomicLong();
    private final AtomicLong newBtCount = new AtomicLong();

    private Location lastLoc = null;
    private long lastLocWhen = 0L;
    private final DeathHandler deathHandler;
    private final SharedPreferences prefs;

    public enum NetworkFilter {
        WIFI("type = 'W'"),
        BT("type IN ('B','E')"),
        CELL("type IN ('G','C','L','D','N')");

        final String filter;

        NetworkFilter(final String filter) {
            this.filter = filter;
        }

        public String getFilter() {
            return this.filter;
        }
    }

    /**
     * DTO for all-counts query
     */
    public static final class NetworkCatTotals {
        public final long wifi;
        public final long bluetooth;
        public final long cell;

        public NetworkCatTotals(final long wifi, final long bluetooth, final long cell) {
            this.wifi = wifi;
            this.bluetooth = bluetooth;
            this.cell = cell;
        }
    }

    /** used in private addObservation */
    private final ConcurrentLinkedHashMap<String,CachedLocation> previousWrittenLocationsCache =
            new ConcurrentLinkedHashMap<>(64);

    private final static class CachedLocation {
        public Location location;
        public int bestlevel;
        public double bestlat;
        public double bestlon;
        public int mfgrid;
    }

    /** class for queueing updates to the database */
    final static class DBUpdate {
        enum Op {
            OBSERVATION,
            ROUTE_POINT,
            CLEAR_DEFAULT_ROUTE,
            DELETE_ROUTE,
            RECORD_UPLOAD,
            BEGIN_IMPORT,
            FINISH_IMPORT,
            CLEAR_DATABASE
        }

        public final Op op;
        public final Network network;
        public final int level;
        public final Location location;
        public final boolean newForRun;
        public final boolean frequencyChanged;
        public final boolean typeMorphed;
        public final int external;
        public final int wifiVisible;
        public final int cellVisible;
        public final int btVisible;
        public final long runId;
        public final CountDownLatch completion;
        public final AtomicInteger result;
        public final AtomicReference<Exception> error;
        public final List<ContentValues> uploads;
        /** the scan behind a WiFi observation, or null */
        public final ScanResult scanResult;

        public DBUpdate( final Network network, final int level, final Location location, final boolean newForRun, final boolean frequencyChanged, final boolean typeMorphed ) {
            this(network, level, location, newForRun, frequencyChanged, typeMorphed, 0, null);
        }

        public DBUpdate( final Network network, final int level, final Location location, final boolean newForRun, final boolean frequencyChanged, final boolean typeMorphed, final int external, final ScanResult scanResult ) {
            this.op = Op.OBSERVATION;
            this.network = network;
            this.level = level;
            this.location = location;
            this.newForRun = newForRun;
            this.frequencyChanged = frequencyChanged;
            this.typeMorphed = typeMorphed;
            this.external = external;
            this.wifiVisible = 0;
            this.cellVisible = 0;
            this.btVisible = 0;
            this.runId = 0L;
            this.completion = null;
            this.result = null;
            this.error = null;
            this.uploads = null;
            this.scanResult = scanResult;
        }

        private DBUpdate(final Op op, final Location location, final int wifiVisible,
                         final int cellVisible, final int btVisible, final long runId,
                         final CountDownLatch completion, final AtomicInteger result,
                         final AtomicReference<Exception> error) {
            this(op, location, wifiVisible, cellVisible, btVisible, runId, completion, result, error, null);
        }

        private DBUpdate(final Op op, final Location location, final int wifiVisible,
                         final int cellVisible, final int btVisible, final long runId,
                         final CountDownLatch completion, final AtomicInteger result,
                         final AtomicReference<Exception> error, final List<ContentValues> uploads) {
            this.op = op;
            this.network = null;
            this.level = 0;
            this.location = location;
            this.newForRun = true;
            this.frequencyChanged = false;
            this.typeMorphed = false;
            this.external = 0;
            this.wifiVisible = wifiVisible;
            this.cellVisible = cellVisible;
            this.btVisible = btVisible;
            this.runId = runId;
            this.completion = completion;
            this.result = result;
            this.error = error;
            this.uploads = uploads;
            this.scanResult = null;
        }

        static DBUpdate routePoint(final Location location, final int wifiVisible,
                                   final int cellVisible, final int btVisible, final long runId) {
            return new DBUpdate(Op.ROUTE_POINT, location, wifiVisible, cellVisible, btVisible,
                    runId, null, null, null);
        }

        static DBUpdate clearDefaultRoute() {
            return new DBUpdate(Op.CLEAR_DEFAULT_ROUTE, null, 0, 0, 0, 0L, null, null, null);
        }

        static DBUpdate deleteRoute(final long runId, final CountDownLatch completion,
                                    final AtomicReference<Exception> error) {
            return new DBUpdate(Op.DELETE_ROUTE, null, 0, 0, 0, runId, completion, null, error);
        }

        static DBUpdate recordUpload(final List<ContentValues> uploads, final CountDownLatch completion,
                                     final AtomicReference<Exception> error) {
            return new DBUpdate(Op.RECORD_UPLOAD, null, 0, 0, 0, 0L, completion, null, error, uploads);
        }

        static DBUpdate importState(final Op op, final String transId, final CountDownLatch completion,
                                    final AtomicReference<Exception> error) {
            final ContentValues values = new ContentValues();
            values.put("wigle_trans_id", transId);
            return new DBUpdate(op, null, 0, 0, 0, 0L, completion, null, error, Collections.singletonList(values));
        }

        static DBUpdate clearDatabase(final CountDownLatch completion, final AtomicInteger result,
                                      final AtomicReference<Exception> error) {
            return new DBUpdate(Op.CLEAR_DATABASE, null, 0, 0, 0, 0L, completion, result, error);
        }

        boolean isObservation() {
            return op == Op.OBSERVATION;
        }
    }

    /** holder for updates which we'll attempt to interpolate based on timing */
    final static class DBPending {
        public final Network network;
        public final int level;
        public final boolean newForRun;
        public final long when; // in MS
        public final boolean frequencyChanged;
        public final boolean typeMorphed;
        public final ScanResult scanResult;

        public DBPending( final Network network, final int level, final boolean newForRun, boolean frequencyChanged, boolean typeMorphed,
                          final ScanResult scanResult) {
            this.network = network;
            this.level = level;
            this.newForRun = newForRun;
            this.when = System.currentTimeMillis();
            this.frequencyChanged = frequencyChanged;
            this.typeMorphed = typeMorphed;
            this.scanResult = scanResult;
        }
    }

    /**
     * Return a new live helper without blocking, so it is safe on the UI thread. Any previous
     * helper is told to shut down, and the new worker waits for it to release the file.
     * Never reuses a still-running helper: a finishing activity would close it under a new
     * activity that had borrowed it.
     */
    // static, since helpers are replaced when the activity is recreated
    private static final AtomicInteger CLEAR_COUNT = new AtomicInteger(0);

    public static DatabaseHelper acquire(final Context context, final SharedPreferences prefs) {
        synchronized (OWNER_LOCK) {
            final DatabaseHelper helper = new DatabaseHelper(context, prefs);
            if (owner != null) {
                Logging.info("shutting down previous DatabaseHelper before opening another");
                owner.signalShutdown();
                helper.predecessor = owner;
            }
            owner = helper;
            helper.start();
            return helper;
        }
    }

    /** True once shutdown has begun; this helper will not become usable again. */
    public boolean isShutdown() {
        return done.get();
    }

    private DatabaseHelper( final Context context, final SharedPreferences prefs ) {
        this.context = context.getApplicationContext();
        this.prefs = prefs;
        setName("dbworker-" + getName());
        this.deathHandler = new DeathHandler();
    }

    public SQLiteDatabase getDB() throws DBException {
        checkDB();
        return db;
    }

    /**
     * Tracked read used by {@link net.wigle.wigleandroid.background.PooledQueryExecutor} so a
     * checkpoint can see live readers. Prefer this over {@link #getDB()} plus a raw query.
     */
    public Cursor query(final String sql, final String[] args) throws DBException {
        checkDB();
        return trackedQuery(sql, args);
    }

    /**
     * Count is best-effort; a leaked cursor is still a leak. Close is idempotent so adapter
     * swap/update paths that close twice do not drive the count negative.
     */
    private Cursor trackedQuery(final String sql, final String[] args) {
        final Cursor inner = db.rawQuery(sql, args);
        openTrackedCursors.incrementAndGet();
        return new TrackedCursor(inner);
    }

    private final class TrackedCursor extends CursorWrapper {
        private final AtomicBoolean closed = new AtomicBoolean(false);

        TrackedCursor(final Cursor cursor) {
            super(cursor);
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                try {
                    super.close();
                } finally {
                    openTrackedCursors.decrementAndGet();
                }
            }
        }
    }

    private static class DeathHandler extends Handler {
        private boolean fired = false;

        public DeathHandler() {
        }

        @Override
        public void handleMessage( final Message msg ) {
            if ( fired ) {
                return;
            }
            fired = true;

            final Bundle bundle = msg.peekData();
            String error = "unknown";
            if ( bundle == null ) {
                Logging.error("no bundle in msg: " + msg);
            }
            else {
                error = bundle.getString( ERROR );
            }

            final MainActivity mainActivity = MainActivity.getMainActivity();
            if (null != mainActivity) {
                final Intent errorReportIntent = new Intent(mainActivity, ErrorReportActivity.class);
                errorReportIntent.putExtra(ERROR_REPORT_DIALOG, error);
                mainActivity.startActivity(errorReportIntent);
            }
        }
    }

    /** True if this database can have saved details of WiFi networks */
    public boolean hasWifiDetails() {
        return wifiScanWriter != null;
    }

    public int getQueueSize() {
        return queue.size();
    }

    @Override
    public void run() {
        try {
            Logging.info( "starting db thread" );

            Logging.info( "setting db thread priority (-20 highest, 19 lowest) to: " + DB_PRIORITY );
            Process.setThreadPriority( DB_PRIORITY );
            workerTid = Process.myTid();

            closePredecessor();

            try {
                // keep checking done, these counts take a while
                if ( ! done.get() ) {
                    getNetworkCountFromDB();
                }
                if ( ! done.get() ) {
                    getLocationCountFromDB();
                }
//        if ( ! done.get() ) {
//          MainActivity.info("gsm count: " + getNetworkCountFromDB(NetworkType.GSM));
//        }
//        if ( ! done.get() ) {
//          MainActivity.info("cdma count: " + getNetworkCountFromDB(NetworkType.CDMA));
//        }
            }
            catch ( DBException ex ) {
                if ( ! done.get() ) {
                    deathDialog( "getting counts from DB", ex );
                }
            }

            final List<DBUpdate> drain = new ArrayList<>();
            while ( ! done.get() ) {
                try {
                    checkDB();
                    drain.clear();
                    drain.add( queue.take() );
                    final long startTime = System.currentTimeMillis();

                    // give other thread some time
                    Thread.yield();

                    // now that we've taken care of the one, see if there's more we can do in this transaction
                    // try to drain some more
                    queue.drainTo( drain, MAX_DRAIN - 1 );
                    final int drainSize = drain.size();

                    int countdown = 10;
                    int busyCountdown = BUSY_RETRIES;
                    boolean attempted = false;
                    // these are off the queue already, so try once even if shutdown has begun
                    while ( countdown > 0 && ! ( attempted && done.get() ) ) {
                        attempted = true;
                        try {
                            synchronized(TRANS_LOCK) {
                                applyDrain(drain);
                            }
                            countdown = 0;
                        }
                        catch ( SQLiteConstraintException ex ) {
                            Logging.warn("DB run loop constraint ex, countdown: " + countdown + " ex: " + ex );
                            countdown--;
                        }
                        catch ( SQLiteDatabaseLockedException ex ) {
                            Logging.warn("DB run loop locked, retries left: " + busyCountdown + " ex: " + ex );
                            busyCountdown--;
                            if ( busyCountdown <= 0 ) {
                                failWaiters(drain, ex);
                                throw ex;
                            }
                            MainActivity.sleep(100L);
                        }
                        catch ( Exception ex ) {
                            Logging.warn("DB run loop ex, countdown: " + countdown + " ex: " + ex );
                            countdown--;
                            if ( countdown <= 0 ) {
                                failWaiters(drain, ex);
                                // give up
                                throw ex;
                            }
                            MainActivity.sleep(100L);
                        }
                    }

                    if ( countdown > 0 && done.get() ) {
                        failWaiters(drain, new DBException("db closed", null));
                    }

                    final long delay = System.currentTimeMillis() - startTime;
                    if ( delay > 1000L ) {
                        Logging.info( "db run loop took: " + delay + " ms. drainSize: " + drainSize );
                    }
                }
                catch ( final InterruptedException ex ) {
                    // no worries
                    Logging.info("db queue take interrupted");
                }
                catch ( IllegalStateException | SQLiteException | DBException ex ) {
                    if ( ! done.get() ) {
                        deathDialog( "DB run loop", ex );
                    }
                    MainActivity.sleep(100L);
                } finally {
                    if ( db != null && db.isOpen() && db.inTransaction() ) {
                        try {
                            db.endTransaction();
                        }
                        catch ( Exception ex ) {
                            Logging.error( "exception in db.endTransaction: " + ex, ex );
                        }
                    }
                }
            }
        }
        catch ( final Throwable throwable ) {
            if ( ! done.get() ) { // ALIBI: no need to crash / error if this was a query post-terminate.
                MainActivity.writeError(Thread.currentThread(), throwable, context);
                throw new RuntimeException("DatabaseHelper throwable: " + throwable, throwable);
            } else {
                Logging.warn("DB error during shutdown - ignoring: ", throwable);
            }
        }

        workerTid = 0;
        Logging.info("db worker thread shutting down");
        failQueuedWaiters(new DBException("db worker shutting down", null));
    }

    public void deathDialog( String message, Exception ex ) {
        // send message to the handler that will get this dialog on the activity thread
        Logging.error( "db exception. " + message + ": " + ex, ex );
        MainActivity.writeError(Thread.currentThread(), ex, context);
        final Bundle bundle = new Bundle();
        final String dialogMessage = MainActivity.getBaseErrorMessage( ex, true );
        bundle.putString( ERROR, dialogMessage );
        bundle.putSerializable( EXCEPTION, ex );
        final Message msg = new Message();
        msg.setData(bundle);
        deathHandler.sendMessage(msg);
    }

    private void open() {
        // if(true) throw new SQLiteException("meat puppets");

        final String dbFilename = DATABASE_NAME;
        boolean doCreateNetwork = false;
        boolean doCreateLocation = false;
        boolean doCreateRoute = false;
        Logging.info("opening: " + dbFilename );

        db = context.openOrCreateDatabase( dbFilename, Context.MODE_PRIVATE, null );

        // Android's API also grows the connection pool so readers can proceed during a write.
        // Returns false on filesystems that cannot host the WAL (old FAT/SD); we then keep
        // the platform rollback journal rather than forcing PERSIST.
        if (db.enableWriteAheadLogging()) {
            Logging.info("WAL enabled");
            // WAL already fsyncs the log; FULL would fsync the main file on every drain too
            execPragma("PRAGMA synchronous = NORMAL");
        } else {
            Logging.warn("WAL not available; using rollback journal");
        }
        execPragma("PRAGMA busy_timeout = " + BUSY_TIMEOUT_MS);

        if ( ! tableExists( db, NETWORK_TABLE ) ) {
            Logging.info( "network table missing, will create" );
            doCreateNetwork = true;
        }
        if ( ! tableExists( db, LOCATION_TABLE ) ) {
            Logging.info( "location table missing, will create" );
            doCreateLocation = true;
        }
        if ( ! tableExists( db, ROUTE_TABLE ) ) {
            Logging.info( "route table missing, will create" );
            doCreateRoute = true;
        }

        if ( doCreateNetwork ) {
            Logging.info( "creating network table" );
            try {
                db.execSQL(NETWORK_CREATE);
                if ( db.getVersion() == 0 ) {
                    // only diff to version 1 is the "type" column in network table
                    db.setVersion(1);
                }
                if ( db.getVersion() == 1 ) {
                    // only diff to version 2 is the "bestlevel", "bestlat", "bestlon" columns in network table
                    db.setVersion(2);
                }
                if (db.getVersion() == 2) {
                    // only diff to version 3 is the "external" column on the location table
                    db.setVersion(3);
                }
            }
            catch ( final SQLiteException ex ) {
                Logging.error( "sqlite exception: " + ex, ex );
            }
        }

        if ( doCreateLocation ) {
            Logging.info( "creating location table" );
            try {
                db.execSQL(LOCATION_CREATE);
                createFreshLocationObservationIndex();
                // ALIBI: location ids restart, so existing scan details would point at unrelated rows
                WifiScanWriter.dropTables(db);
                if ( db.getVersion() >= 6 ) {
                    WifiScanWriter.createTables(db);
                }
                // new database, reset a marker, if any
                final Editor edit = prefs.edit();
                edit.putLong( PreferenceKeys.PREF_DB_MARKER, 0L );
                edit.apply();
            }
            catch ( final SQLiteException ex ) {
                Logging.error( "sqlite exception: " + ex, ex );
            }
        }

        if ( doCreateRoute ) {
            Logging.info( "creating route table" );
            try {
                db.execSQL(ROUTE_CREATE);
                // new database, start with route Zero
                final Editor edit = prefs.edit();
                edit.putLong( PreferenceKeys.PREF_ROUTE_DB_RUN, 0L );
                edit.apply();
            }
            catch ( final SQLiteException ex ) {
                Logging.error( "sqlite exception: " + ex, ex );
            }
        }

        // VACUUM turned off, this takes a long long time (20 min), and has little effect since we're not using DELETE
        // MainActivity.info("Vacuuming db");
        // db.execSQL( "VACUUM" );
        // MainActivity.info("Vacuuming done");

        // we don't need to know how many we wrote
        db.execSQL( "PRAGMA count_changes = false" );
        // keep transactions in memory until committed
        db.execSQL( "PRAGMA temp_store = MEMORY" );

        Logging.info( "database version: " + db.getVersion() );
        if ( db.getVersion() == 0 ) {
            Logging.info("upgrading db from 0 to 1");
            try {
                db.execSQL( "ALTER TABLE network ADD COLUMN type text not null default '" + NetworkType.WIFI.getCode() + "'" );
                db.setVersion(1);
            }
            catch ( SQLiteException ex ) {
                Logging.info("ex: " + ex, ex);
                if ( "duplicate column name".equals( ex.toString() ) ) {
                    db.setVersion(1);
                }
            }
        }
        // ALIBI: each step falls through to the next, so an old database fully upgrades in a single open
        if ( db.getVersion() == 1 ) {
            Logging.info("upgrading db from 1 to 2");
            try {
                db.execSQL( "ALTER TABLE network ADD COLUMN bestlevel integer not null default 0" );
                db.execSQL( "ALTER TABLE network ADD COLUMN bestlat double not null default 0");
                db.execSQL( "ALTER TABLE network ADD COLUMN bestlon double not null default 0");
                db.setVersion(2);
            }
            catch ( SQLiteException ex ) {
                Logging.info("ex: " + ex, ex);
                if ( "duplicate column name".equals( ex.toString() ) ) {
                    db.setVersion(2);
                }
            }
        }
        if ( db.getVersion() == 2) {
            Logging.info("upgrading db from 2 to 3");
            try {
                db.execSQL( "ALTER TABLE "+LOCATION_TABLE+" ADD COLUMN external integer not null default 0" );
                db.setVersion(3);
            } catch ( SQLiteException ex ) {
                Logging.info("ex: " + ex, ex);
                if ( "duplicate column name".equals( ex.toString() ) ) {
                    db.setVersion(3);
                }
            }
        }
        if ( db.getVersion() == 3) {
            Logging.info("upgrading db from 3 to 4");
            try {
                // ALIBI: fresh databases are stamped version 3, but their create statements already have these columns
                addColumnIfMissing( NETWORK_TABLE, "rcois", "text not null default ''" );
                addColumnIfMissing( NETWORK_TABLE, "mfgrid", "integer not null default 0" );
                addColumnIfMissing( NETWORK_TABLE, "service", "text not null default ''" );
                addColumnIfMissing( LOCATION_TABLE, "mfgrid", "integer not null default 0" );
                db.setVersion(4);
            } catch ( SQLiteException ex ) {
                Logging.error("failed upgrading db from 3 to 4: " + ex, ex);
            }
        }
        if ( db.getVersion() == 4) {
            Logging.info("upgrading db from 4 to 5");
            try {
                if ( ! tableExists( db, UPLOAD_TABLE ) ) {
                    db.execSQL(UPLOAD_CREATE);
                }
                db.setVersion(5);
            } catch ( SQLiteException ex ) {
                Logging.error("failed upgrading db from 4 to 5: " + ex, ex);
            }
        }
        if ( db.getVersion() == 5) {
            Logging.info("upgrading db from 5 to 6");
            try {
                WifiScanWriter.createTables(db);
                db.setVersion(6);
            } catch ( SQLiteException ex ) {
                Logging.error("failed upgrading db from 5 to 6: " + ex, ex);
            }
        }

        // drop index, was never publicly released
        db.execSQL("DROP INDEX IF EXISTS type");

        createRouteRunIdIndex();
        compileStatements();
    }

    private void compileStatements() {
        closeCompiledStatements();
        insertNetwork = db.compileStatement( "INSERT INTO "+NETWORK_TABLE
                + " (bssid,ssid,frequency,capabilities,lasttime,lastlat,lastlon,type,bestlevel,bestlat,bestlon,rcois,mfgrid,service) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)" );

        insertLocationExternal = db.compileStatement( "INSERT INTO " + LOCATION_TABLE
                + " (bssid,level,lat,lon,altitude,accuracy,time,external,mfgrid) VALUES (?,?,?,?,?,?,?,?,?)" );

        updateNetwork = db.compileStatement( "UPDATE "+NETWORK_TABLE+" SET"
                + " lasttime = ?, lastlat = ?, lastlon = ? WHERE bssid = ?" );

        updateNetworkMetadata = db.compileStatement( "UPDATE "+NETWORK_TABLE+" SET"
                + " bestlevel = ?, bestlat = ?, bestlon = ?, ssid = ?, frequency = ?, capabilities = ?, rcois = ?, mfgrid = ?, service = ? WHERE bssid = ?" );

        updateNetworkType = db.compileStatement( "UPDATE "+NETWORK_TABLE+" SET"
                + " type = ? WHERE bssid = ?" );

        insertRoute = db.compileStatement( "INSERT INTO "+ROUTE_TABLE
                + " (run_id,wifi_visible,cell_visible,bt_visible,lat,lon,altitude,accuracy,time) VALUES (?,?,?,?,?,?,?,?,?)" );

        if ( db.getVersion() >= 6 ) {
            wifiScanWriter = new WifiScanWriter(db);
        }
    }

    private void closeCompiledStatements() {
        insertNetwork = closeQuietly(insertNetwork);
        insertLocationExternal = closeQuietly(insertLocationExternal);
        updateNetwork = closeQuietly(updateNetwork);
        updateNetworkMetadata = closeQuietly(updateNetworkMetadata);
        insertRoute = closeQuietly(insertRoute);
        if (wifiScanWriter != null) {
            try {
                wifiScanWriter.close();
            } catch (final Exception ex) {
                Logging.info("scan writer close: " + ex);
            }
            wifiScanWriter = null;
        }
        updateNetworkType = closeQuietly(updateNetworkType);
    }

    private static SQLiteStatement closeQuietly(final SQLiteStatement statement) {
        if (statement != null) {
            try {
                statement.close();
            } catch (final Exception ex) {
                Logging.info("statement close: " + ex);
            }
        }
        return null;
    }

    private void createFreshLocationObservationIndex() {
        try {
            db.execSQL( LOCATION_BSSID_ID_INDEX_CREATE );
        }
        catch ( final SQLiteException ex ) {
            Logging.warn( "fresh location observation index: " + ex );
        }
    }

    private void createRouteRunIdIndex() {
        try {
            db.execSQL( ROUTE_RUN_ID_INDEX_CREATE );
        }
        catch ( final SQLiteException ex ) {
            Logging.warn( "route run_id index: " + ex );
        }
    }

    /**
     * Fold WAL frames into the main file. The cursor must be stepped or SQLite never
     * runs the pragma. TRUNCATE also resets the WAL so a copy of the main file is complete,
     * but it cannot finish while a reader still holds a snapshot — use FULL in that case.
     */
    private void checkpointWal() {
        if (db == null || !db.isOpen() || !db.isWriteAheadLoggingEnabled()) {
            return;
        }
        final int readers = openTrackedCursors.get();
        if (readers > 0) {
            Logging.info("WAL TRUNCATE skipped, " + readers + " readers open");
            runWalCheckpoint("FULL");
            return;
        }
        if (!runWalCheckpoint("TRUNCATE")) {
            runWalCheckpoint("FULL");
        }
    }

    private void waitForReaders(final long timeoutMs) {
        final long deadline = System.currentTimeMillis() + timeoutMs;
        while (openTrackedCursors.get() > 0 && System.currentTimeMillis() < deadline) {
            MainActivity.sleep(50L);
        }
        final int remaining = openTrackedCursors.get();
        if (remaining > 0) {
            Logging.warn("still " + remaining + " DB readers after " + timeoutMs + " ms");
        }
    }

    /** Assignment PRAGMAs still return a row; {@link SQLiteDatabase#execSQL} rejects that. */
    private void execPragma(final String sql) {
        try (Cursor cursor = db.rawQuery(sql, null)) {
            cursor.moveToFirst();
        }
    }

    private boolean runWalCheckpoint(final String mode) {
        try (Cursor cursor = db.rawQuery("PRAGMA wal_checkpoint(" + mode + ")", null)) {
            if (!cursor.moveToFirst()) {
                Logging.warn("WAL checkpoint " + mode + " returned no row");
                return false;
            }
            final int busy = cursor.getInt(0);
            Logging.info("WAL checkpoint " + mode
                    + " busy=" + busy
                    + " log=" + cursor.getInt(1)
                    + " checkpointed=" + cursor.getInt(2));
            return busy == 0;
        } catch (final SQLiteException ex) {
            Logging.warn("WAL checkpoint " + mode + " failed: " + ex);
            return false;
        }
    }

    /**
     * Begin shutdown and return immediately; a background thread waits for the worker to exit and
     * closes the connection. That wait is unbounded (SQLite calls ignore interrupts, and closing
     * mid-write is unsafe), so it must never happen on the UI thread.
     * @param onClosed run on the background thread when the close has finished or failed
     */
    public void closeAsync(final Runnable onClosed) {
        signalShutdown();
        new Thread(() -> {
            try {
                closeExclusive();
                synchronized (OWNER_LOCK) {
                    if (owner == this) {
                        owner = null;
                    }
                }
            } catch (final RuntimeException ex) {
                Logging.error("db close failed: " + ex, ex);
            } finally {
                if (onClosed != null) {
                    onClosed.run();
                }
            }
        }, "dbcloser").start();
    }

    /** Ask the worker to exit as soon as it can. Does not block. */
    private void signalShutdown() {
        done.set(true);
        shutdownSignal.cancel();
        interrupt();
        // something is now waiting on the worker, so stop throttling it
        final int tid = workerTid;
        if (tid != 0) {
            try {
                Process.setThreadPriority(tid, Process.THREAD_PRIORITY_DEFAULT);
            } catch (final IllegalArgumentException | SecurityException ex) {
                Logging.info("db worker priority not raised: " + ex);
            }
        }
    }

    private void closePredecessor() {
        if (predecessor == null) {
            return;
        }
        try {
            predecessor.closeExclusive();
        } catch (final RuntimeException ex) {
            Logging.error("closing previous db helper failed: " + ex, ex);
        }
        predecessor = null;
    }

    private void closeExclusive() {
        synchronized (closeLock) {
            if (fullyClosed) {
                return;
            }
            signalShutdown();
            if (Thread.currentThread() != this) {
                waitForWorkerExit();
            }
            waitForReaders(2000L);
            synchronized (this) {
                checkpointWal();
                closeCompiledStatements();
                if (db != null) {
                    try {
                        if (db.isOpen()) {
                            db.close();
                        }
                    } catch (final SQLiteException ex) {
                        Logging.error("db close after worker exit: " + ex, ex);
                    }
                    db = null;
                }
                fullyClosed = true;
            }
            failQueuedWaiters(new DBException("db closed", null));
        }
    }

    /**
     * Interrupt {@code take()} until the worker leaves {@link #run()}. Does not hold
     * {@code this}, so the worker can still finish a {@link #checkDB()} that needs that lock.
     */
    private void waitForWorkerExit() {
        boolean closerInterrupted = false;
        long waitedMs = 0L;
        while (isAlive()) {
            interrupt();
            try {
                join(250L);
            } catch (final InterruptedException ex) {
                closerInterrupted = true;
            }
            waitedMs += 250L;
            if (isAlive() && waitedMs % 5000L == 0L) {
                Logging.warn("waiting for db worker to exit, waited " + waitedMs + " ms");
            }
        }
        if (closerInterrupted) {
            Thread.currentThread().interrupt();
        }
    }

    public synchronized void checkDB() throws DBException {
        if (done.get()) {
            throw new DBException("db closed", null);
        }
        ensureOpen();
    }

    /**
     * As {@link #checkDB()}, but allowed during shutdown, so a batch that has already started can
     * commit instead of rolling back.
     */
    private synchronized void ensureOpen() throws DBException {
        if (fullyClosed) {
            throw new DBException("db closed", null);
        }
        if ( db == null || ! db.isOpen() ) {
            Logging.info( "re-opening db in checkDB" );
            try {
                open();
            }
            catch ( SQLiteException ex ) {
                throw new DBException("checkDB", ex);
            }
        }
    }

    public void blockingAddExternalObservation(final Network network, final Location location, final boolean newForRun )
            throws InterruptedException {

        if (done.get()) {
            throw new InterruptedException("db closed");
        }
        // ALIBI: leave room in the queue, or live scans end up in fast mode (or dropped) during an import
        while (queue.size() >= MAX_EXTERNAL_QUEUE && !done.get()) {
            Thread.sleep(EXTERNAL_QUEUE_WAIT_MS);
        }
        final DBUpdate update = new DBUpdate( network, network.getLevel(), location, newForRun, false, false, 1, null );
        queue.put(update);
    }

    /**
     * Queue a record of a locally-originated upload, one row per transid.
     * @param transIds the transids the server assigned to the upload
     * @param startMarker the first location _id in the upload, or null if it had no rows
     * @param endMarker the last location _id in the upload (the new DB marker), or null if it had no rows
     */
    public void recordLocalUpload(final List<String> transIds, final Long startMarker, final Long endMarker)
            throws InterruptedException {
        if (done.get()) {
            throw new InterruptedException("db closed");
        }
        final List<ContentValues> uploads = new ArrayList<>();
        for (final String transId : transIds) {
            final ContentValues values = new ContentValues();
            values.put("wigle_trans_id", transId);
            values.put("local_origin", 1);
            values.put("import_state", IMPORT_STATE_PRESENT);
            values.put("start_marker", startMarker);
            values.put("end_marker", endMarker);
            uploads.add(values);
        }
        queue.put(DBUpdate.recordUpload(uploads, null, null));
    }

    /**
     * Queue a note that an upload's observations are about to be imported. Call before queueing them.
     */
    public void recordImportStarted(final String transId) throws InterruptedException {
        if (done.get()) {
            throw new InterruptedException("db closed");
        }
        queue.put(DBUpdate.importState(DBUpdate.Op.BEGIN_IMPORT, transId, null, null));
    }

    /**
     * Note that all of an upload's observations have been queued, waiting until they and the note are
     * written. Blocking: not for the main thread.
     */
    public void recordImportFinished(final String transId) throws DBException {
        enqueueAndWait(DBUpdate.importState(DBUpdate.Op.FINISH_IMPORT, transId,
                new CountDownLatch(1), new AtomicReference<>()));
    }

    /**
     * Record uploads known from the server and local files, waiting for the write. Blocking: not for the
     * main thread. Uploads that already have rows are left as they are.
     * @param localOriginByTransId transids, and whether each was uploaded from this device
     * @return the transids that have rows afterward
     */
    public Set<String> recordMigratedUploads(final Map<String, Boolean> localOriginByTransId) throws DBException {
        final List<ContentValues> uploads = new ArrayList<>();
        for (final Map.Entry<String, Boolean> entry : localOriginByTransId.entrySet()) {
            final ContentValues values = new ContentValues();
            values.put("wigle_trans_id", entry.getKey());
            values.put("local_origin", entry.getValue() ? 1 : 0);
            values.put("import_state", IMPORT_STATE_PRESENT);
            uploads.add(values);
        }
        enqueueAndWait(DBUpdate.recordUpload(uploads, new CountDownLatch(1), new AtomicReference<>()));
        // ALIBI: insert failures don't fail the batch, so check what's really there
        return getUploadRecords(localOriginByTransId.keySet()).keySet();
    }

    /** what we know about an upload */
    public static final class UploadRecord {
        /** whether it was uploaded from this device */
        public final boolean localOrigin;
        /** one of the IMPORT_STATE constants */
        public final int importState;

        private UploadRecord(final boolean localOrigin, final int importState) {
            this.localOrigin = localOrigin;
            this.importState = importState;
        }
    }

    /**
     * Look up tracked uploads
     * @param transIds the transids to look for
     * @return the records of those that have them, by transid
     */
    public Map<String, UploadRecord> getUploadRecords(final Collection<String> transIds) throws DBException {
        checkDB();
        final Map<String, UploadRecord> result = new HashMap<>();
        if (!tableExists(db, UPLOAD_TABLE)) {
            return result;
        }
        for (final String transId : transIds) {
            if (transId == null) {
                continue;
            }
            try (Cursor cursor = trackedQuery("SELECT local_origin, import_state FROM " + UPLOAD_TABLE
                    + " WHERE wigle_trans_id = ?", new String[]{transId})) {
                if (cursor.moveToFirst()) {
                    result.put(transId, new UploadRecord(cursor.getInt(0) != 0, cursor.getInt(1)));
                }
            }
        }
        return result;
    }

    /**
     * Identify imported observations already stored, so a retried import can skip them. Scans the whole
     * location table, since older databases have no useful index: call once per import, not per row.
     * @return keys as made by {@link #observationKey}
     */
    public Set<String> getExternalObservationKeys(final long fromTime, final long toTime) throws DBException {
        checkDB();
        final Set<String> result = new HashSet<>();
        try (Cursor cursor = trackedQuery("SELECT bssid,level,lat,lon,time FROM " + LOCATION_TABLE
                + " WHERE external = 1 AND time BETWEEN ? AND ?",
                new String[]{Long.toString(fromTime), Long.toString(toTime)})) {
            while (cursor.moveToNext()) {
                result.add(observationKey(cursor.getString(0), cursor.getInt(1), cursor.getDouble(2),
                        cursor.getDouble(3), cursor.getLong(4)));
            }
        }
        return result;
    }

    public static String observationKey(final String bssid, final int level, final double lat,
                                        final double lon, final long time) {
        return bssid + '|' + level + '|' + lat + '|' + lon + '|' + time;
    }

    public boolean addObservation( final Network network, final Location location, final boolean newForRun ) {
        try {
            return addObservation(network, network.getLevel(), location, newForRun, false, false, null);
        }
        catch (final IllegalMonitorStateException ex) {
            Logging.error("exception adding network: " + ex, ex);
        }
        return false;
    }

    /**
     * Add an observation along with the details of the scan it came from
     * @param scanResult what Android reported, or null to not keep the details
     */
    public boolean addWifiObservation( final Network network, final ScanResult scanResult, final Location location,
                                       final boolean newForRun ) {
        try {
            return addObservation(network, network.getLevel(), location, newForRun, false, false, scanResult);
        }
        catch (final IllegalMonitorStateException ex) {
            Logging.error("exception adding network: " + ex, ex);
        }
        return false;
    }

    public boolean addObservation( final Network network, final Location location, final boolean newForRun,
                                   final boolean frequencyChanged, final boolean typeMorphed  ) {
        try {
            return addObservation(network, network.getLevel(), location, newForRun, frequencyChanged, typeMorphed, null);
        }
        catch (final IllegalMonitorStateException ex) {
            Logging.error("exception adding network: " + ex, ex);
        }
        return false;
    }

    private boolean addObservation( final Network network, final int level, final Location location,
                                    final boolean newForRun, final boolean frequencyChanged, final boolean typeMorphed,
                                    final ScanResult scanResult ) {

        final DBUpdate update = new DBUpdate( network, level, location, newForRun, frequencyChanged, typeMorphed, 0, scanResult );

        // data is lost if queue is full!
        boolean added = queue.offer( update );
        if ( ! added ) {
            Logging.info( "queue full, not adding: " + network.getBssid() + " ssid: " + network.getSsid() );
            if ( System.currentTimeMillis() - prevQueueCullTime > QUEUE_CULL_TIMEOUT ) {
                Logging.info("culling queue. size: " + queue.size() );
                // go thru the queue, cull out anything not newForRun
                for ( Iterator<DBUpdate> it = queue.iterator(); it.hasNext(); ) {
                    final DBUpdate val = it.next();

                    if ( ! val.isObservation() || val.newForRun || val.typeMorphed || val.frequencyChanged) {
                        continue;
                    }
                    it.remove();
                }
                Logging.info("culled queue. size now: " + queue.size() );
                added = queue.offer( update );
                if ( ! added ) {
                    Logging.info( "queue still full, couldn't add: " + network.getBssid() );
                }
                prevQueueCullTime = System.currentTimeMillis();
            }

        }
        return added;
    }

    /**
     * Run a drain batch as one transaction, then any CLEAR_DATABASE after that commit so DROP TABLE
     * does not invalidate compiled statements mid-batch. Observation waiters are released as soon as
     * their transaction commits so a later clear failure cannot cause a retry that would insert twice.
     */
    private void applyDrain(final List<DBUpdate> drain) throws DBException {
        boolean clearDatabase = false;
        boolean committed = false;
        db.beginTransaction();
        try {
            final int drainSize = drain.size();
            for (int i = 0; i < drainSize; i++) {
                final DBUpdate update = drain.get(i);
                if (update.op == DBUpdate.Op.CLEAR_DATABASE) {
                    clearDatabase = true;
                    continue;
                }
                applyUpdate(update, drainSize);
            }
            db.setTransactionSuccessful();
            db.endTransaction();
            committed = true;
        } finally {
            if (db.inTransaction()) {
                db.endTransaction();
            }
            if (!committed && wifiScanWriter != null) {
                wifiScanWriter.forgetWritten();
            }
        }
        for (final DBUpdate update : drain) {
            if (update.op != DBUpdate.Op.CLEAR_DATABASE) {
                completeWaiter(update, 1, null);
            }
        }
        if (clearDatabase) {
            try {
                final int cleared = applyClearDatabase();
                for (final DBUpdate update : drain) {
                    if (update.op == DBUpdate.Op.CLEAR_DATABASE) {
                        completeWaiter(update, cleared, null);
                    }
                }
            } catch (final Exception ex) {
                for (final DBUpdate update : drain) {
                    if (update.op == DBUpdate.Op.CLEAR_DATABASE) {
                        completeWaiter(update, 0, ex);
                    }
                }
                Logging.error("clear database after queued writes failed: " + ex, ex);
            }
        }
    }

    private void applyUpdate(final DBUpdate update, final int drainSize) throws DBException {
        switch (update.op) {
            case OBSERVATION:
                addObservation(update, drainSize);
                break;
            case ROUTE_POINT:
                applyRoutePoint(update);
                break;
            case CLEAR_DEFAULT_ROUTE:
                applyClearDefaultRoute();
                break;
            case DELETE_ROUTE:
                applyDeleteRoute(update.runId);
                break;
            case RECORD_UPLOAD:
                applyRecordUpload(update);
                break;
            case BEGIN_IMPORT:
            case FINISH_IMPORT:
                applyImportState(update);
                break;
            case CLEAR_DATABASE:
                // deferred until after the observation transaction commits
                break;
        }
    }

    private void applyRoutePoint(final DBUpdate update) {
        if (insertRoute == null || update.location == null) {
            return;
        }
        final Location location = update.location;
        if (location.getTime() == 0L) {
            return;
        }
        final double accuracy = location.getAccuracy();
        if (accuracy >= MIN_ROUTE_LOCATION_PRECISION_METERS || accuracy <= 0.0d) {
            return;
        }
        if (lastLoggedLocation != null
                && !(lastLoggedLocation.distanceTo(location) > MIN_ROUTE_LOCATION_DIFF_METERS
                && (location.getTime() - lastLoggedLocation.getTime() > MIN_ROUTE_LOCATION_DIFF_TIME))) {
            return;
        }
        insertRoute.bindLong(1, update.runId);
        insertRoute.bindLong(2, update.wifiVisible);
        insertRoute.bindLong(3, update.cellVisible);
        insertRoute.bindLong(4, update.btVisible);
        insertRoute.bindDouble(5, location.getLatitude());
        insertRoute.bindDouble(6, location.getLongitude());
        insertRoute.bindDouble(7, location.getAltitude());
        insertRoute.bindDouble(8, location.getAccuracy());
        insertRoute.bindLong(9, location.getTime());
        final long start = System.currentTimeMillis();
        try {
            insertRoute.execute();
            lastLoggedLocation = location;
            currentRoutePointCount.incrementAndGet();
            logTime(start, "db route point added");
        } catch (IllegalStateException | SQLException ex) {
            logTime(start, "db route point add failed: " + ex);
        }
    }

    private void applyClearDefaultRoute() throws DBException {
        ensureOpen();
        if (null != db) {
            db.execSQL(CLEAR_DEFAULT_ROUTE);
        }
    }

    private void applyDeleteRoute(final long runId) throws DBException {
        ensureOpen();
        if (null != db) {
            db.execSQL(DELETE_ROUTE_BY_ID, new Object[]{runId});
            Logging.info("Deleted route run_id=" + runId);
        }
    }

    private void applyRecordUpload(final DBUpdate update) throws DBException {
        ensureOpen();
        if (!tableExists(db, UPLOAD_TABLE)) {
            Logging.info("no upload table, not recording upload");
            return;
        }
        for (final ContentValues values : update.uploads) {
            try {
                final long id = db.insertWithOnConflict(UPLOAD_TABLE, null, values,
                        SQLiteDatabase.CONFLICT_IGNORE);
                if (id == -1L) {
                    Logging.warn("upload not recorded (already present?): " + values);
                }
            } catch (final SQLiteDatabaseLockedException ex) {
                // let the worker retry the batch
                throw ex;
            } catch (final SQLException ex) {
                // ALIBI: upload bookkeeping shouldn't roll back observations in the same batch
                Logging.error("failed to record upload: " + values + " ex: " + ex, ex);
            }
        }
    }

    private void applyImportState(final DBUpdate update) throws DBException {
        ensureOpen();
        if (!tableExists(db, UPLOAD_TABLE)) {
            Logging.info("no upload table, not recording import");
            return;
        }
        final ContentValues values = new ContentValues(update.uploads.get(0));
        final String transId = values.getAsString("wigle_trans_id");
        try {
            if (update.op == DBUpdate.Op.BEGIN_IMPORT) {
                values.put("local_origin", 0);
                values.put("import_state", IMPORT_STATE_IN_PROGRESS);
                // an existing row keeps its origin and markers
                if (db.insertWithOnConflict(UPLOAD_TABLE, null, values, SQLiteDatabase.CONFLICT_IGNORE) == -1L) {
                    db.execSQL("UPDATE " + UPLOAD_TABLE + " SET import_state = " + IMPORT_STATE_IN_PROGRESS
                            + " WHERE wigle_trans_id = ?", new Object[]{transId});
                }
            } else {
                // ALIBI: if the database was cleared mid-import, the state's been reset and should stay that way
                db.execSQL("UPDATE " + UPLOAD_TABLE + " SET import_state = " + IMPORT_STATE_PRESENT
                        + " WHERE wigle_trans_id = ? AND import_state = " + IMPORT_STATE_IN_PROGRESS,
                        new Object[]{transId});
            }
        } catch (final SQLiteDatabaseLockedException ex) {
            // let the worker retry the batch
            throw ex;
        } catch (final SQLException ex) {
            // ALIBI: upload bookkeeping shouldn't roll back observations in the same batch
            Logging.error("failed to record import of " + transId + ": " + ex, ex);
        }
    }

    private void completeWaiter(final DBUpdate update, final int result, final Exception error) {
        if (update.completion == null) {
            return;
        }
        if (error != null && update.error != null) {
            update.error.set(error);
        }
        if (update.result != null) {
            update.result.set(result);
        }
        update.completion.countDown();
    }

    private void failWaiters(final List<DBUpdate> drain, final Exception error) {
        for (final DBUpdate update : drain) {
            completeWaiter(update, 0, error);
        }
    }

    private void failQueuedWaiters(final Exception error) {
        DBUpdate update;
        while ((update = queue.poll()) != null) {
            completeWaiter(update, 0, error);
        }
    }

    private void enqueue(final DBUpdate update) {
        if (done.get()) {
            Logging.warn("db closed, dropping " + update.op);
            completeWaiter(update, 0, new DBException("db closed", null));
            return;
        }
        if (!queue.offer(update)) {
            Logging.warn("db queue full, dropping " + update.op);
            completeWaiter(update, 0, new DBException("db queue full", null));
        }
    }

    private void enqueueAndWait(final DBUpdate update) throws DBException {
        if (done.get()) {
            throw new DBException("db closed", null);
        }
        if (!isAlive() || Thread.currentThread() == this) {
            applyNow(update);
            final Exception error = update.error != null ? update.error.get() : null;
            if (error instanceof DBException) {
                throw (DBException) error;
            }
            if (error != null) {
                throw new DBException("db write failed", error);
            }
            return;
        }
        try {
            queue.put(update);
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new DBException("interrupted waiting to enqueue db write", ex);
        }
        try {
            update.completion.await();
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new DBException("interrupted waiting for db write", ex);
        }
        final Exception error = update.error != null ? update.error.get() : null;
        if (error instanceof DBException) {
            throw (DBException) error;
        }
        if (error != null) {
            throw new DBException("db write failed", error);
        }
    }

    private void applyNow(final DBUpdate update) throws DBException {
        SQLiteDatabaseLockedException lastLocked = null;
        for (int attempt = 0; attempt < BUSY_RETRIES; attempt++) {
            try {
                synchronized (TRANS_LOCK) {
                    checkDB();
                    if (update.op == DBUpdate.Op.CLEAR_DATABASE) {
                        final int cleared = applyClearDatabase();
                        completeWaiter(update, cleared, null);
                        return;
                    }
                    db.beginTransaction();
                    try {
                        applyUpdate(update, 1);
                        db.setTransactionSuccessful();
                    } finally {
                        if (db.inTransaction()) {
                            db.endTransaction();
                        }
                    }
                    completeWaiter(update, 1, null);
                    return;
                }
            } catch (final SQLiteDatabaseLockedException ex) {
                lastLocked = ex;
                Logging.warn("applyNow locked, attempt " + (attempt + 1) + "/" + BUSY_RETRIES + " ex: " + ex);
                MainActivity.sleep(100L);
            }
        }
        completeWaiter(update, 0, lastLocked);
        throw new DBException("db locked", lastLocked);
    }

    @SuppressWarnings("deprecation")
    private void addObservation( final DBUpdate update, final int drainSize ) throws DBException {
        ensureOpen();
        if (insertNetwork == null || insertLocationExternal == null
                || updateNetwork == null || updateNetworkMetadata == null) {

            Logging.warn("A stored procedure is null, not adding observation");
            return;
        }
        final Network network = update.network;
        final Location location = update.location;
        final String bssid = network.getBssid();
        final String[] bssidArgs = new String[]{ bssid };

        long lasttime = 0;
        double lastlat = 0;
        double lastlon = 0;
        int bestlevel = 0;
        double bestlat = 0;
        double bestlon = 0;
        int prevMfgrId = 0;
        boolean isNew = false;

        // STEP 1: verify location
        // first try cache
        final CachedLocation prevWrittenLocation = previousWrittenLocationsCache.get( bssid );
        if ( prevWrittenLocation != null ) {
            // cache hit!
            lasttime = prevWrittenLocation.location.getTime();
            lastlat = prevWrittenLocation.location.getLatitude();
            lastlon = prevWrittenLocation.location.getLongitude();
            bestlevel = prevWrittenLocation.bestlevel;
            bestlat = prevWrittenLocation.bestlat;
            bestlon = prevWrittenLocation.bestlon;
            prevMfgrId = prevWrittenLocation.mfgrid;
            // MainActivity.info( "db cache hit. bssid: " + network.getBssid() );
        }
        else {
            // cache miss, get the last values from the db, if any
            long start = System.currentTimeMillis();
            // SELECT: can't precompile, as it has more than 1 result value
            final Cursor cursor = trackedQuery("SELECT lasttime,lastlat,lastlon,bestlevel,bestlat,bestlon,mfgrid FROM network WHERE bssid = ?", bssidArgs );
            logTime( start, "db network queried " + bssid );
            if ( cursor.getCount() == 0 ) {
                insertNetwork.bindString( 1, bssid );
                insertNetwork.bindString( 2, network.getSsid() );
                insertNetwork.bindLong( 3, network.getFrequency() );
                insertNetwork.bindString( 4, network.getCapabilities() );
                insertNetwork.bindLong( 5, location.getTime() );
                insertNetwork.bindDouble( 6, location.getLatitude() );
                insertNetwork.bindDouble( 7, location.getLongitude() );
                insertNetwork.bindString( 8, network.getType().getCode() );
                insertNetwork.bindLong( 9, network.getLevel() );
                insertNetwork.bindDouble( 10, location.getLatitude() );
                insertNetwork.bindDouble( 11, location.getLongitude() );
                insertNetwork.bindString( 12, network.getRcoisOrBlank() );
                insertNetwork.bindLong( 13, network.getBleMfgrIdAsInt() );
                insertNetwork.bindString( 14, network.getBleServiceUuidsAsString() );

                start = System.currentTimeMillis();
                // INSERT
                insertNetwork.execute();
                logTime( start, "db network inserted: " + bssid + " drainSize: " + drainSize );

                // update the count
                networkCount.incrementAndGet();
                isNew = true;

                final Network cacheNetwork = MainActivity.getNetworkCache().get( bssid );
                if (cacheNetwork != null) {
                    cacheNetwork.setIsNew();
                    MainActivity.updateNetworkOnMap(network);
                }

                // to make sure this new network's location is written
                // don't update stack lasttime,lastlat,lastlon variables
            }
            else {
                // MainActivity.info("db using cursor values: " + network.getBssid() );
                cursor.moveToFirst();
                lasttime = cursor.getLong(0);
                lastlat = cursor.getDouble(1);
                lastlon = cursor.getDouble(2);
                bestlevel = cursor.getInt(3);
                bestlat = cursor.getDouble(4);
                bestlon = cursor.getDouble(5);
                prevMfgrId = cursor.getInt(6);
            }
            try {
                cursor.close();
            }
            catch ( NoSuchElementException ex ) {
                // weird error cropping up
                Logging.info("the weird close-cursor exception: " + ex );
            }
        }

        if ( isNew ) {
            newNetworkCount.incrementAndGet();
            if ( NetworkType.WIFI.equals( network.getType() ) ) {
                newWifiCount.incrementAndGet();
            } else if ( NetworkType.BT.equals( network.getType() ) || NetworkType.BLE.equals( network.getType() ) ) {
                newBtCount.incrementAndGet();
            } else if ( NetworkType.NFC.equals( network.getType() ) ) {
                //TODO:
            } else {
                newCellCount.incrementAndGet();
            }
        }

        final boolean fastMode = isFastMode();

        //STEP 2: evaluate lat/lon diff
        final long now = System.currentTimeMillis();
        final double latDiff = Math.abs(lastlat - location.getLatitude());
        final double lonDiff = Math.abs(lastlon - location.getLongitude());
        final boolean levelChange = bestlevel <= (update.level - LEVEL_CHANGE) ;
        final boolean smallChange = latDiff > SMALL_LATLON_CHANGE || lonDiff > SMALL_LATLON_CHANGE;
        final boolean mediumChange = latDiff > MEDIUM_LATLON_CHANGE || lonDiff > MEDIUM_LATLON_CHANGE;
        final boolean bigChange = latDiff > BIG_LATLON_CHANGE || lonDiff > BIG_LATLON_CHANGE;
        // MainActivity.info( "lasttime: " + lasttime + " now: " + now + " ssid: " + network.getSsid()
        //    + " lastlat: " + lastlat + " lat: " + location.getLatitude()
        //    + " lastlon: " + lastlon + " lon: " + location.getLongitude() );
        final boolean smallLocDelay = now - lasttime > SMALL_LOC_DELAY;
        final boolean diffMfgrId = network.getBleMfgrIdAsInt() != prevMfgrId;
        final boolean changeWorthy = mediumChange || (smallLocDelay && smallChange) || levelChange || diffMfgrId;

        final boolean blank = location.getLatitude() == 0 && location.getLongitude() == 0
                && location.getAltitude() == 0 && location.getAccuracy() == 0
                && update.level == 0;

        /*
         * ALIBI: +/-infinite lat/long, 0 timestamp data (even with high accuracy) is gigo
         */
        final boolean likelyJunk = Double.isInfinite(location.getLatitude()) ||
                Double.isInfinite(location.getLongitude()) ||
                location.getTime() == 0L;

        /*
        //debugging path
        if (likelyJunk) {
            MainActivity.info(network.getSsid() + " " + bssid + ") blank: " + blank + "isNew: " + isNew + " bigChange: " + bigChange + " fastMode: " + fastMode
                        + " changeWorthy: " + changeWorthy + " mediumChange: " + mediumChange + " smallLocDelay: " + smallLocDelay
                        + " smallChange: " + smallChange + " latDiff: " + latDiff + " lonDiff: " + lonDiff);
        } */

        // MainActivity.info(network.getSsid() + " " + bssid + ") blank: " + blank + "isNew: " + isNew + " bigChange: " + bigChange + " fastMode: " + fastMode
        //    + " changeWorthy: " + changeWorthy + " mediumChange: " + mediumChange + " smallLocDelay: " + smallLocDelay
        //    + " smallChange: " + smallChange + " latDiff: " + latDiff + " lonDiff: " + lonDiff);

        // ALIBI: the change checks thin out live scans; imported observations were thinned when first recorded
        final boolean external = update.external != 0;
        if ( !blank && (external || isNew || bigChange || (! fastMode && changeWorthy )) ) {
            // MainActivity.info("inserting loc: " + network.getSsid() );
            long start;
            insertLocationExternal.bindString(1, bssid);
            insertLocationExternal.bindLong(2, update.level);  // make sure to use the update's level, network's is mutable...
            insertLocationExternal.bindDouble(3, location.getLatitude());
            insertLocationExternal.bindDouble(4, location.getLongitude());
            insertLocationExternal.bindDouble(5, location.getAltitude());
            insertLocationExternal.bindDouble(6, location.getAccuracy());
            insertLocationExternal.bindLong(7, location.getTime());
            insertLocationExternal.bindLong( 8, update.external);
            insertLocationExternal.bindLong( 9, network.getBleMfgrIdAsInt());
            if (db.isDbLockedByOtherThreads()) {
                // this is kinda lame, make this better
                Logging.error("db locked by another thread, waiting to loc insert. bssid: " + bssid
                        + " drainSize: " + drainSize);
                MainActivity.sleep(1000L);
            }
            start = System.currentTimeMillis();
            // INSERT
            final long locationId = insertLocationExternal.executeInsert();
            logTime(start, "db location inserted: " + bssid + " drainSize: " + drainSize);
            if ( update.scanResult != null && locationId != -1L && wifiScanWriter != null ) {
                wifiScanWriter.write( locationId, bssid, update.scanResult );
            }
            // update the count
            locationCount.incrementAndGet();
            // update the cache
            CachedLocation cached = new CachedLocation();
            cached.location = location;
            cached.bestlevel = update.level;
            cached.bestlat = location.getLatitude();
            cached.bestlon = location.getLongitude();
            cached.mfgrid = network.getBleMfgrIdAsInt();
            if ( external ) {
                // what's imported may be older than what we have: read it from the db next time
                previousWrittenLocationsCache.remove( bssid );
            } else {
                previousWrittenLocationsCache.put( bssid, cached );
            }

            if ( external && ! isNew ) {
                updateNetworkFromExternal( update, lasttime, bestlevel, likelyJunk );
            }
            else if ( ! isNew ) {
                // update the network with the lasttime,lastlat,lastlon
                updateNetwork.bindLong( 1, location.getTime() );
                updateNetwork.bindDouble( 2, location.getLatitude() );
                updateNetwork.bindDouble( 3, location.getLongitude() );
                updateNetwork.bindString( 4, bssid );
                if ( db.isDbLockedByOtherThreads() ) {
                    // this is kinda lame, make this better
                    Logging.error( "db locked by another thread, waiting to net update. bssid: " + bssid
                            + " drainSize: " + drainSize );
                    MainActivity.sleep(1000L);
                }
                start = System.currentTimeMillis();
                // UPDATE
                updateNetwork.execute();
                logTime( start, "db network updated" );


                boolean newBest = (bestlevel == 0 || update.level > bestlevel) &&
                        // https://github.com/wiglenet/wigle-wifi-wardriving/issues/82
                        !likelyJunk;

                // MainActivity.info("META testing network: " + bssid + " newBest: " + newBest + " updatelevel: " + update.level + " bestlevel: " + bestlevel);
                if (newBest) {
                    bestlevel = update.level;
                    bestlat = location.getLatitude();
                    bestlon = location.getLongitude();
                }

                if (update.typeMorphed) {
                    //ALIBI: currently this trick is only used when a BT networks turns out to be BLE
                    //  if this should expand, it's important to update the counts here.
                    updateNetworkType.bindString(1, network.getType().getCode());
                    updateNetworkType.bindString( 2, bssid );
                    start = System.currentTimeMillis();
                    updateNetworkType.execute();
                    logTime( start, "db network type updated" );
                }

                if (smallLocDelay || newBest || update.frequencyChanged || diffMfgrId) {
                    // MainActivity.info("META updating network: " + bssid + " newBest: " + newBest + " updatelevel: " + update.level + " bestlevel: " + bestlevel);
                    updateNetworkMetadata.bindLong( 1, bestlevel );
                    updateNetworkMetadata.bindDouble( 2, bestlat );
                    updateNetworkMetadata.bindDouble( 3, bestlon );
                    updateNetworkMetadata.bindString( 4, network.getSsid() );
                    updateNetworkMetadata.bindLong( 5, network.getFrequency() );
                    updateNetworkMetadata.bindString( 6, network.getCapabilities() );
                    updateNetworkMetadata.bindString( 7, network.getRcoisOrBlank() );
                    updateNetworkMetadata.bindLong( 8, network.getBleMfgrIdAsInt() );
                    updateNetworkMetadata.bindString( 9, network.getBleServiceUuidsAsString() );
                    updateNetworkMetadata.bindString( 10, bssid );

                    start = System.currentTimeMillis();
                    updateNetworkMetadata.execute();
                    logTime( start, "db network metadata updated" );
                }
            }
        }
        // else {
            // MainActivity.info( "db network not changeworthy: " + bssid );
        // }
    }


    /**
     * Update a network we already have from an imported observation, which may be older than what we
     * know, and lacks some fields (RCOIs, manufacturer, services) - so doesn't replace those.
     */
    private void updateNetworkFromExternal( final DBUpdate update, final long lasttime, final int bestlevel,
                                            final boolean likelyJunk ) {
        if ( likelyJunk ) {
            return;
        }
        final Network network = update.network;
        final Location location = update.location;
        final String bssid = network.getBssid();
        if ( location.getTime() > lasttime ) {
            db.execSQL( "UPDATE " + NETWORK_TABLE + " SET lasttime = ?, lastlat = ?, lastlon = ?,"
                    + " ssid = CASE WHEN ? = '' THEN ssid ELSE ? END,"
                    + " capabilities = CASE WHEN ? = '' THEN capabilities ELSE ? END,"
                    + " frequency = CASE WHEN frequency = 0 THEN ? ELSE frequency END"
                    + " WHERE bssid = ?",
                    new Object[]{ location.getTime(), location.getLatitude(), location.getLongitude(),
                            network.getSsid(), network.getSsid(),
                            network.getCapabilities(), network.getCapabilities(),
                            network.getFrequency(), bssid } );
        }
        if ( bestlevel == 0 || update.level > bestlevel ) {
            db.execSQL( "UPDATE " + NETWORK_TABLE + " SET bestlevel = ?, bestlat = ?, bestlon = ? WHERE bssid = ?",
                    new Object[]{ update.level, location.getLatitude(), location.getLongitude(), bssid } );
        }
    }

  /*
   * GPS location interpolation strategy:
   *
   *  . keep track of last seen GPS location, either on location updates,
   *    or when we lose a fix (the current approach)
   *    we record both the location, and when the sample was taken.
   *
   *  . when we do not have a location, keep a "pending" list of observations,
   *    by recording the network information, and a timestamp.
   *
   *  . when we regain a GPS fix, perform two linear interpolations,
   *    one for lat and one for lon, based on the time between the lost and
   *    regained:
   *
   *
   *   lat
   *    | L
   *    |    ?1
   *    |    ?2
   *    |        F
   *    +--------- lon
   *
   *   lost gps at location L (time t0), found gps at location F (time t1),
   *   where are "?1" and "?2" at?
   *
   *   (t is the time we're interploating for, X is lat/lon):
   *      ?.X = L.X + ( t - t0 ) ( ( F.X - L.X ) / ( t1 - t0 ) )
   *
   *   we know when all four points were sampled, so we can make a broad
   *   (i.e. bad) assumption that we moved from L to F at a constant rate
   *   and along a linear path, and fill in the blanks.
   *
   *   this approach can be improved (perhaps) with inertial data from
   *   the accelerometer.
   *
   *   downsides: . this only interpolates, no extrapolation for early
   *                observations before a GPS fix, or late observations after
   *                a loss but before location is found again. it is no more
   *                lossy than previous behavior, which discarded these
   *                observations entirely.
   *              . in-memory queue, so we're tossing pending observations if
   *                the app lifecycles.
   *              . still subject to a "hotel-lobby" effect, where you enter and
   *                exit a large gps-occluded zone via the same door, which
   *                degenerates to a point observation.
   */

    /**
     * mark the last known location where we had a gps fix, when losing it.
     * you can call this all the time, or just on transitions.
     * call order should be lastLocation() -&gt; 0 or more pendingObservation()  -&gt; recoverLocations()
     * @param loc the location we last saw a gps at, assumed to be "now".
     */
    public void lastLocation( final Location loc ) {
        lastLoc = loc;
        lastLocWhen = System.currentTimeMillis();
    }

    /**
     * enqueue a pending observation.
     * if called after lastLocation: when recoverLocations is called, these pending observations will have
     * their locations backfilled and then they'll be added to the database.
     *
     * @param network the mutable network, will have it's level saved out.
     * @param newForRun was this new for the run?
     * @return was the pending observation enqueued
     */
    public boolean pendingObservation( final Network network, final boolean newForRun, final boolean frequencyChanged, final boolean typeMorphed) {
        return pendingObservation( network, newForRun, frequencyChanged, typeMorphed, null );
    }

    /**
     * As {@link #pendingObservation(Network, boolean, boolean, boolean)}, with the details of the scan it came from
     */
    public boolean pendingWifiObservation( final Network network, final ScanResult scanResult, final boolean newForRun ) {
        return pendingObservation( network, newForRun, false, false, scanResult );
    }

    private boolean pendingObservation( final Network network, final boolean newForRun, final boolean frequencyChanged, final boolean typeMorphed,
                                        final ScanResult scanResult ) {
        if ( lastLoc != null ) {
            // modify this to check age at some point on failure. or offer a flush method. or.. something
            DBPending update = new DBPending( network, network.getLevel(), newForRun, frequencyChanged, typeMorphed, scanResult);
            boolean added = pending.offer( update );
            if ( ! added ) {
                if ( System.currentTimeMillis() - prevPendingQueueCullTime > QUEUE_CULL_TIMEOUT ) {
                    Logging.info("culling pending queue. size: " + pending.size() );
                    // go thru the queue, cull out anything not newForRun
                    for ( Iterator<DBPending> it = pending.iterator(); it.hasNext(); ) {
                        final DBPending val = it.next();
                        if ( ! val.newForRun ) {
                            it.remove();
                        }
                    }
                    Logging.info("culled pending queue. size now: " + pending.size() );
                    added = pending.offer( update );
                    if ( ! added ) {
                        Logging.info( "pending queue still full, couldn't add: " + network.getBssid() );
                        // go thru the queue, squash dups.
                        HashSet<String> bssids = new HashSet<>();
                        for ( Iterator<DBPending> it = pending.iterator(); it.hasNext(); ) {
                            final DBPending val = it.next();
                            if ( ! bssids.add( val.network.getBssid() ) ) {
                                it.remove();
                            }
                        }
                        bssids.clear();

                        added = pending.offer( update );
                        if ( ! added ) {
                            Logging.info( "pending queue still full post-dup-purge, couldn't add: " + network.getBssid() );
                        }
                    }
                    prevPendingQueueCullTime = System.currentTimeMillis();
                }
            }
            return added;
        } else {
            return false;
        }
    }

    public void clearPendingObservations() {
        Logging.info("clearing pending observations");
        pending.clear();
    }

    /**
     *  walk any pending observations, lerp from last to recover to fill in their location details, add to the real queue.
     *
     * @param loc where we picked up a gps fix again
     * @return how many locations were recovered.
     */
    public int recoverLocations( final Location loc ) {
        int count = 0;
        long locWhen = System.currentTimeMillis();

        if ( ( lastLoc != null ) && ( ! pending.isEmpty() ) ) {
            final float accuracy = loc.distanceTo( lastLoc );

            if ( locWhen <= lastLocWhen ) { // prevent divide by 0
                locWhen = lastLocWhen + 1;
            }

            final long d_time = MILLISECONDS.toSeconds( locWhen - lastLocWhen );
            Logging.info( "moved " + accuracy + "m without a GPS fix, over " + d_time + "s" );
            // walk the locations and
            // lerp! y = y0 + (t - t0)((y1-y0)/(t1-t0))
            // y = y0 + (t - lastLocWhen)((y1-y0)/d_time);
            final double lat0 = lastLoc.getLatitude();
            final double lon0 = lastLoc.getLongitude();
            final double d_lat = loc.getLatitude() - lat0;
            final double d_lon = loc.getLongitude() - lon0;
            final double lat_ratio = d_lat/d_time;
            final double lon_ratio = d_lon/d_time;

            for ( DBPending pend = pending.poll(); pend != null; pend = pending.poll() ) {

                final long tdiff = MILLISECONDS.toSeconds( pend.when - lastLocWhen );

                // do lat lerp:
                final double lerp_lat = lat0 + ( tdiff * lat_ratio );

                // do lon lerp
                final double lerp_lon = lon0 + ( tdiff * lon_ratio );

                Location lerpLoc = new Location( "lerp" );
                lerpLoc.setLatitude( lerp_lat );
                lerpLoc.setLongitude( lerp_lon );
                lerpLoc.setAccuracy( accuracy );

                // pull this once we're happy.
                //        MainActivity.info( "interpolated to ("+lerp_lat+","+lerp_lon+")" );

                // throw it on the queue!
                if ( addObservation(pend.network, pend.level, lerpLoc, pend.newForRun,
                        pend.frequencyChanged, pend.typeMorphed, pend.scanResult) ) {
                    count++;
                } else {
                    Logging.info( "failed to add "+pend );
                }
                // XXX: altitude? worth it?
            }
            // return
            Logging.info( "recovered "+count+" location"+(count==1?"":"s")+" with the power of lerp");
        }

        lastLoc = null;
        return count;
    }

    private void logTime( final long start, final String string ) {
        long diff = System.currentTimeMillis() - start;
        if ( diff > 150L ) {
            Logging.info( string + " in " + diff + " ms" );
        }
    }

    /**
     * Queue a new point for the specified route. The insert runs on the db worker so it
     * shares the connection and transaction with observation writes.
     */
    public void logRouteLocation (final Location location, final int wifiVisible, final int cellVisible, final int btVisible, final long runId) {
        if (location == null) {
            Logging.error("Null location in logRouteLocation");
            return;
        }
        if (done.get()) {
            Logging.error("unable to log route point due to closing DB");
            return;
        }
        final double accuracy = location.getAccuracy();
        if (location.getTime() == 0L
                || accuracy >= MIN_ROUTE_LOCATION_PRECISION_METERS
                || accuracy <= 0.0d) {
            return;
        }
        enqueue(DBUpdate.routePoint(location, wifiVisible, cellVisible, btVisible, runId));
    }

    public boolean isFastMode() {
        boolean fastMode = (queue.size() * 100) / MAX_QUEUE > 75;
        // queue is filling up, go to fast mode, only write new networks or big changes
        return fastMode;
    }

    /**
     * get the number of networks new to the db for this run
     * @return number of new networks
     */
    public long getNewNetworkCount() {
        return newNetworkCount.get();
    }

    public long getNewWifiCount() {
        return newWifiCount.get();
    }

    public long getNewCellCount() {
        return newCellCount.get();
    }

    public long getNewBtCount() {
        return newBtCount.get();
    }

    public long getNetworkCount() {
        return networkCount.get();
    }

    public long getCurrentRoutePointCount() { return currentRoutePointCount.get(); }

    public long getRoutePointCount(long routeId) {
        try {
            checkDB();
            try (Cursor cursor = trackedQuery(ROUTE_COUNT_QUERY, new String[]{String.valueOf(routeId)})) {
                cursor.moveToFirst();
                return cursor.getLong(0);
            }
        } catch (Exception e) {
            return 0L;
        }
    }

    public void getNetworkCountFromDB() throws DBException {
        networkCount.set( getCountFromDB( NETWORK_TABLE ) );
    }

//  private long getNetworkCountFromDB(NetworkType type) {
//    return getCountFromDB( NETWORK_TABLE + " WHERE type = '" + type.getCode() + "'" );
//  }

    public long getLocationCount() {
        return locationCount.get();
    }

    private void getLocationCountFromDB() throws DBException {
        long start = System.currentTimeMillis();
        final long count = getMaxIdFromDB( LOCATION_TABLE );
        long end = System.currentTimeMillis();
        Logging.info( "loc count: " + count + " in: " + (end-start) + "ms" );
        locationCount.set( count );
        setupMaxidDebug( count );
    }

    private void setupMaxidDebug( final long locCount ) {
        final SharedPreferences prefs = context.getSharedPreferences( PreferenceKeys.SHARED_PREFS, 0 );
        final long maxid = prefs.getLong( PreferenceKeys.PREF_DB_MARKER, -1L );
        final Editor edit = prefs.edit();
        final long oldMaxDb = prefs.getLong( PreferenceKeys.PREF_MAX_DB, locCount );
        edit.putLong( PreferenceKeys.PREF_MAX_DB, locCount );

        if ( maxid == -1L ) {
            if ( locCount > 0 ) {
                // there is no preference set, yet there are locations, this is likely
                // a developer testing a new install on an old db, so set the pref.
                Logging.info( "setting db marker to: " + locCount );
                edit.putLong( PreferenceKeys.PREF_DB_MARKER, locCount );
            }
        }
        else if (maxid > locCount || (maxid == 0 && oldMaxDb == 0 && locCount > 10000)) {
            final long newMaxid = Math.max(0, locCount - 10000);
            Logging.warn("db marker: " + maxid + " greater than location count: " + locCount
                    + ", setting to: " + newMaxid);
            edit.putLong( PreferenceKeys.PREF_DB_MARKER, newMaxid );
        }
        edit.apply();
    }

    private long getCountFromDB( final String table ) throws DBException {
        checkDB();
        try (Cursor cursor = db.rawQuery("SELECT COUNT(*) FROM " + table, null, shutdownSignal)) {
            return cursor.moveToFirst() ? cursor.getLong(0) : 0L;
        } catch (final OperationCanceledException ex) {
            throw new DBException("db closed", ex);
        }
    }

    /** table presence check (avoids COUNT(*) in {@link #open()}). */
    private static boolean tableExists( final SQLiteDatabase database, final String tableName ) {
        try (Cursor c = database.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1",
                new String[]{ tableName } ) ) {
            return c.moveToFirst();
        }
    }

    private void addColumnIfMissing( final String table, final String column, final String definition ) {
        try (Cursor c = db.rawQuery( "PRAGMA table_info(" + table + ")", null )) {
            final int nameIndex = c.getColumnIndexOrThrow( "name" );
            while ( c.moveToNext() ) {
                if ( column.equalsIgnoreCase( c.getString( nameIndex ) ) ) {
                    return;
                }
            }
        }
        db.execSQL( "ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition );
    }

    private long getMaxIdFromDB( final String table ) throws DBException {
        checkDB();
        try (Cursor cursor = trackedQuery("select MAX(_id) FROM " + table, null)) {
            cursor.moveToFirst();
            final long count = cursor.getLong(0);
            return count;
        }
    }
    public long getWiFiNetsWthLocCountFromDB() throws DBException {
        checkDB();
        try (Cursor cursor = trackedQuery(LOCATED_WIFI_COUNT_QUERY, null)) {
            cursor.moveToFirst();
            return cursor.getLong(0);
        }
    }

    /**
     * get counts for network categories
     */
    public NetworkCatTotals getNetworkTotalsByKindFromDB() throws DBException {
        checkDB();
        try (Cursor cursor = trackedQuery(NETWORK_TOTALS_BY_KIND_QUERY, null)) {
            cursor.moveToFirst();
            return new NetworkCatTotals(cursor.getLong(0), cursor.getLong(1), cursor.getLong(2));
        }
    }

    public Network getNetwork( final String bssid ) {
        // check cache
        Network retval = MainActivity.getNetworkCache().get( bssid );
        if ( retval == null ) {
            Cursor cursor;
            cursor = null;
            try {
                checkDB();
                final String[] args = new String[]{ bssid };
                cursor = trackedQuery("select ssid,frequency,capabilities,type,lastlat,lastlon,bestlat,bestlon,rcois,mfgrid,service,bestlevel,lasttime FROM "
                        + NETWORK_TABLE
                        + " WHERE bssid = ?", args);
                if ( cursor.getCount() > 0 ) {
                    cursor.moveToFirst();
                    final String ssid = cursor.getString(0);
                    final int frequency = cursor.getInt(1);
                    final String capabilities = cursor.getString(2);
                    final float lastlat = cursor.getFloat(4);
                    final float lastlon = cursor.getFloat(5);
                    final float bestlat = cursor.getFloat(6);
                    final float bestlon = cursor.getFloat(7);
                    final String rcois = cursor.getString(8);
                    final int mfgridInt = cursor.getInt(9);
                    final String service = cursor.getString(10);
                    final int level = cursor.getInt(11);
                    final long lastTime = cursor.getLong(12);

                    Integer mfgrid = null;
                    if (mfgridInt != 0) mfgrid = mfgridInt;
                    List<String> serviceUUIDs = service.isEmpty() ? null :
                            new ArrayList<>(Arrays.asList(service.split(" ")));

                    final NetworkType type = NetworkType.typeForCode( cursor.getString(3) );
                    retval = new Network( bssid, ssid, frequency, capabilities, level, type, serviceUUIDs, mfgrid, lastTime, null /*TODO: BLE address type*/ );
                    if (bestlat != 0 && bestlon != 0) {
                        retval.setLatLng( new LatLng(bestlat, bestlon) );
                    } else {
                        retval.setLatLng( new LatLng(lastlat, lastlon) );
                    }
                    if (!rcois.isEmpty()) {
                        retval.setRcois(rcois);
                    }


                    MainActivity.getNetworkCache().put( bssid, retval );
                }
            } catch (DBException ex ) {
                deathDialog( "getNetwork", ex );
            } finally {
                if (cursor != null) {
                    cursor.close();
                }
            }
        }
        return retval;
    }

    /**
     * Set the WPS manufacturer of a WiFi network that doesn't have one, if it was saved. Not for the main thread.
     */
    public void loadWpsManufacturer( final Network network ) {
        if ( network.getWpsManufacturer() != null || ! NetworkType.WIFI.equals( network.getType() ) || ! hasWifiDetails() ) {
            return;
        }
        try ( Cursor cursor = query( "SELECT manufacturer FROM " + WifiScanWriter.AP_INFO_TABLE + " WHERE bssid = ?",
                new String[]{ network.getBssid() } ) ) {
            if ( cursor.moveToFirst() ) {
                network.setWpsManufacturer( cursor.getString(0) );
            }
        } catch ( DBException ex ) {
            Logging.warn( "unable to load WPS manufacturer: " + ex );
        }
    }

    public Cursor locationIterator( final long fromId ) throws DBException {
        checkDB();
        Logging.info( "locationIterator fromId: " + fromId );
        final String[] args = new String[]{ Long.toString( fromId ) };
        return trackedQuery( "SELECT _id,bssid,level,lat,lon,altitude,accuracy,time,mfgrid FROM location WHERE _id > ? AND external = 0", args );
    }

    public Cursor networkIterator(final NetworkFilter filter) throws DBException {
        checkDB();
        Logging.info( "networkIterator (filtered)" );
        final String[] args = new String[]{};
        return trackedQuery( "SELECT bssid,ssid,frequency,capabilities,lasttime,lastlat,lastlon,bestlevel,type,rcois,mfgrid,service FROM network WHERE "+filter.getFilter(), args );
    }

    public Cursor routeIterator(final long routeId) throws DBException {
        checkDB();
        Logging.info( "routeIterator" );
        final String[] args = new String[]{String.valueOf(routeId)};
        return trackedQuery( "SELECT lat,lon,altitude,time FROM route WHERE run_id = ?", args );
    }

    public Cursor routeMetaIterator() throws DBException {
        checkDB();
        Logging.info( "routeMetaIterator" );
        final String[] args = new String[]{};
        //ALIBI: we'd love to parameterize min observations here, but SQLite rawQuery doesn't seem to respect ? parameterization in HAVING statements.
        return trackedQuery( "SELECT _id, run_id, MIN(time) AS starttime, MAX(time) AS endtime, count(_id) AS obs FROM route GROUP BY run_id HAVING obs >= 20 ORDER BY time DESC", args);
    }

    public Cursor currentRouteIterator() throws DBException {
        checkDB();
        Logging.info( "routeIterator" );
        final String[] args = new String[]{};
        return trackedQuery( "SELECT lat,lon,altitude,time FROM route WHERE run_id = (SELECT MAX(run_id) FROM route)", args );
    }

    public void clearDefaultRoute() throws DBException {
        if (done.get()) {
            throw new DBException("db closed", null);
        }
        try {
            queue.put(DBUpdate.clearDefaultRoute());
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new DBException("interrupted waiting to enqueue default-route clear", ex);
        }
    }

    /**
     * Delete a route and all its points by run_id. Blocks until the worker has applied the delete
     * so callers can refresh UI against the new contents.
     * @param runId the run_id of the route to delete
     * @throws DBException if the database is unavailable
     */
    public void deleteRoute(long runId) throws DBException {
        final CountDownLatch completion = new CountDownLatch(1);
        final AtomicReference<Exception> error = new AtomicReference<>();
        enqueueAndWait(DBUpdate.deleteRoute(runId, completion, error));
    }

    public Cursor getCurrentVisibleRouteIterator(SharedPreferences prefs) throws DBException{
            Logging.info("currentRouteIterator");
            checkDB();
            if (prefs == null || !prefs.getBoolean(PreferenceKeys.PREF_VISUALIZE_ROUTE, false)) {
                return null;
            }
            boolean logRoutes = prefs.getBoolean(PreferenceKeys.PREF_LOG_ROUTES, false);
            final long visibleRouteId = logRoutes ? prefs.getLong(PreferenceKeys.PREF_ROUTE_DB_RUN, 0L) : 0L;
            final String[] args = new String[]{String.valueOf(visibleRouteId)};
            return trackedQuery("SELECT lat,lon FROM route WHERE run_id = ?", args);
    }

    public Cursor getSingleNetwork( final String bssid, final NetworkFilter filter ) throws DBException {
        checkDB();
        final String[] args = new String[]{bssid};
        return trackedQuery(
                "SELECT bssid,ssid,frequency,capabilities,lasttime,lastlat,lastlon,bestlevel,type,rcois,mfgrid,service FROM network WHERE bssid = ? AND "+ filter.getFilter(), args );
    }


    public Pair<Boolean,String> copyDatabase(final BackupRunnable task) {
        final File file = context.getDatabasePath(DATABASE_NAME);
        String outputFilename = "backup-" + System.currentTimeMillis() + SQL_EXT;
        // fold committed WAL frames into the main file before we copy only that file
        synchronized (TRANS_LOCK) {
            try {
                if (!done.get()) {
                    checkDB();
                    checkpointWal();
                }
            } catch (final DBException ex) {
                Logging.warn("WAL checkpoint before backup skipped: " + ex);
            }
        }
        Pair<Boolean,String> result;
        try (InputStream input = new FileInputStream(file)){
            FileOutputStream output = FileUtility.createFile(context, outputFilename, false);
            byte[] buffer = new byte[1024];
            int bytesRead;
            final long total = file.length();
            long read = 0;
            while( (bytesRead = input.read(buffer)) > 0){
                output.write(buffer, 0, bytesRead);
                read += bytesRead;
                int percent = (int)( (read*100)/total );
                // MainActivity.info("percent: " + percent + " read: " + read + " total: " + total );
                task.setProgress( percent );
            }
            output.close();
            final File outputFile = new File(FileUtility.getBackupPath(context), outputFilename);
            result = new Pair<>(Boolean.TRUE, outputFile.getAbsolutePath());
        } catch ( IOException ex ) {
            Logging.error("backup failure: " + ex, ex);
            result = new Pair<>(Boolean.FALSE, "ERROR: " + ex);
        }

        return result;
    }

    /**
     * @return 1 if the database was cleared, 0 on failure or if refused because other database work is running
     */
    public int clearDatabase() {
        try (DbSemaphore.Hold hold = DbSemaphore.tryBegin(DbSemaphore.Kind.CLEAR)) {
            if (hold == null) {
                Logging.warn(DbSemaphore.current() + " running, refusing to clear database");
                return 0;
            }
            final CountDownLatch completion = new CountDownLatch(1);
            final AtomicInteger result = new AtomicInteger(0);
            final AtomicReference<Exception> error = new AtomicReference<>();
            enqueueAndWait(DBUpdate.clearDatabase(completion, result, error));
            return result.get();
        } catch (final DBException ex) {
            Logging.error("queued clear database failed: " + ex, ex);
            return 0;
        }
    }

    /**
     * @return how many times the database has been cleared in this process: lets long-running work tell if
     * a clear happened while it wasn't holding {@link DbSemaphore}
     */
    public static int getClearCount() {
        return CLEAR_COUNT.get();
    }

    private int applyClearDatabase() {
        // ALIBI: counted even if it fails, since part of it may have happened
        CLEAR_COUNT.incrementAndGet();
        boolean ok = false;
        try {
            ensureOpen();
            closeCompiledStatements();
            db.beginTransaction();
            Logging.info( "deleting location table" );
            db.execSQL(LOCATION_DELETE);

            Logging.info( "deleting wifi scan tables" );
            WifiScanWriter.dropTables(db);

            Logging.info( "deleting network table" );
            db.execSQL(NETWORK_DELETE);

            Logging.info( "deleting route table" );
            db.execSQL(ROUTE_DELETE);

            if ( tableExists( db, UPLOAD_TABLE ) ) {
                // ALIBI: keep upload history, but location ids restart after the drop, so old markers would
                // point at unrelated rows - and the uploads' observations are no longer present.
                Logging.info( "resetting upload table" );
                db.execSQL(UPLOAD_RESET);
            }

            Logging.info( "creating network table" );
            db.execSQL(NETWORK_CREATE);
            if ( db.getVersion() == 0 ) {
                // only diff to version 1 is the "type" column in network table
                db.setVersion(1);
            }
            if ( db.getVersion() == 1 ) {
                // only diff to version 2 is the "bestlevel", "bestlat", "bestlon" columns in network table
                db.setVersion(2);
            }
            Logging.info( "creating location table" );
            db.execSQL(LOCATION_CREATE);
            createFreshLocationObservationIndex();
            WifiScanWriter.createTables(db);
            db.execSQL(ROUTE_CREATE);
            createRouteRunIdIndex();
            db.setTransactionSuccessful();
            networkCount.set( 0 );
            locationCount.set( 0 );
            currentRoutePointCount.set( 0 );
            lastLoggedLocation = null;
            previousWrittenLocationsCache.clear();
            ok = true;
            //TODO: update list header count
        } catch ( final SQLiteException | DBException ex ) {
            Logging.error( "sqlite exception: " + ex, ex );
        } finally {
            if ( db != null && db.inTransaction() ) {
                db.endTransaction();
            }
        }
        try {
            compileStatements();
        } catch (final Exception compileEx) {
            Logging.error("unable to recompile statements after clear: " + compileEx, compileEx);
            return 0;
        }
        return ok ? 1 : 0;
    }
}
