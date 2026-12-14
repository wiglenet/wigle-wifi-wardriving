package net.wigle.wigleandroid.background;

import static net.wigle.wigleandroid.WigleService.UPLOAD_COMPLETE_INTENT;
import static net.wigle.wigleandroid.WigleService.UPLOAD_FAILED_INTENT;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.os.Bundle;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentActivity;

import net.wigle.wigleandroid.TokenAccess;
import net.wigle.wigleandroid.db.DBException;
import net.wigle.wigleandroid.db.DatabaseHelper;
import net.wigle.wigleandroid.db.DbSemaphore;
import net.wigle.wigleandroid.MainActivity;
import net.wigle.wigleandroid.R;
import net.wigle.wigleandroid.WiGLEAuthException;
import net.wigle.wigleandroid.model.Network;
import net.wigle.wigleandroid.model.api.UploadReseponse;
import net.wigle.wigleandroid.net.RequestCompletedListener;
import net.wigle.wigleandroid.net.WiGLEApiManager;
import net.wigle.wigleandroid.util.BuildReleaseTag;
import net.wigle.wigleandroid.util.FileAccess;
import net.wigle.wigleandroid.util.FileUtility;
import net.wigle.wigleandroid.util.Logging;
import net.wigle.wigleandroid.util.PreferenceKeys;
import net.wigle.wigleandroid.util.UrlConfig;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import org.apache.commons.csv.DuplicateHeaderMode;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.nio.BufferOverflowException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.text.DecimalFormat;
import java.text.FieldPosition;
import java.text.NumberFormat;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.stream.Collectors;

import javax.net.ssl.SSLException;

/**
 * Output files as WiGLE.net CSV v1.6 ( <a href="https://api.wigle.net/csvFormat-1_6.html">specified on the site</a> ) with progress state
 * Created by arkasha on 2/6/17.
 */

public class ObservationUploader extends AbstractProgressApiRequest {

    private static final String COMMA = ",";
    private static final String NEWLINE = "\n";
    private static final CSVFormat CSV_FORMAT;

    private final boolean justWriteFile; // flag indicating that this is export to FS-only
    private final boolean writeEntireDb; // flag indicating output of the entire DB
    private final boolean writeRun; // flag indicating output of the current run only
    private final boolean limitFileForUpload; // if this is for upload, respect server upload cap

    Status status;

    // WiGLE CSV format 1.6 rows header
    public final static String CSV_COLUMN_HEADERS = "MAC,SSID,AuthMode,FirstSeen,Channel,Frequency,RSSI,CurrentLatitude,CurrentLongitude,AltitudeMeters,AccuracyMeters,RCOIs,MfgrId,Type";

    // state object for upload progress
    private static class CountStats {
        int byteCount;
        int lineCount;
        boolean rowsCapped;
        Long firstId; // first location _id written, null if none
    }

    // CSV output configuration
    static {
        // Use the default (RFC4180) settings, except no carriage return on line end
        final CSVFormat.Builder builder = CSVFormat.Builder.create();
        builder.setDelimiter(',');
        builder.setQuote('"');
        builder.setRecordSeparator("\n"); // only change from default, not "\r\n"
        builder.setIgnoreEmptyLines(true);
        builder.setDuplicateHeaderMode(DuplicateHeaderMode.ALLOW_ALL);
        CSV_FORMAT = builder.build();
    }

    public ObservationUploader(final FragmentActivity context,
                               final DatabaseHelper dbHelper, final ApiListener listener,
                               boolean justWriteFile, boolean writeEntireDb, boolean writeRun) {
        super(context, dbHelper, "ApiUL", null, UrlConfig.FILE_POST_URL, false,
                true, false, false,
                AbstractApiRequest.REQUEST_POST, listener, true);
        this.justWriteFile = justWriteFile;
        if (writeRun && writeEntireDb) {
            throw new IllegalArgumentException("Cannot specify both individual run and entire db");
        }
        this.writeEntireDb = writeEntireDb;
        this.writeRun = writeRun;
        this.limitFileForUpload = !justWriteFile && !writeEntireDb;
    }

    @Override
    protected void subRun() throws WiGLEAuthException {
        try {
            if ( justWriteFile ) {
                try (DbSemaphore.Hold hold = tryAcquireDb(DbSemaphore.Kind.EXPORT)) {
                    if (hold != null) {
                        status = justWriteFile();
                    }
                }
            } else {
                final DbSemaphore.Hold hold = tryAcquireDb(DbSemaphore.Kind.UPLOAD);
                if (hold != null) {
                    try {
                        doRun(hold);
                    } catch (final Throwable t) {
                        // nothing was sent
                        hold.close();
                        throw t;
                    }
                }
            }
        } catch ( final InterruptedException ex ) {
            Logging.info( "file upload interrupted" );
        } catch (final WiGLEAuthException waex) {
            // ALIBI: allow auth exception through
            throw waex;
        } catch ( final Throwable throwable ) {
            MainActivity.writeError( Thread.currentThread(), throwable, context );
            throw new RuntimeException( "ObservationUploader throwable: " + throwable, throwable );
        } finally {
            // tell the listener
            if (listener != null) {
                listener.requestComplete(null, false);
            }
        }
    }

    /** @param hold closed once the upload is done with, which may be after this returns */
    private void doRun(final DbSemaphore.Hold hold) throws InterruptedException, WiGLEAuthException {
        final String username = getUsername();
        final String password = getPassword();

        final Bundle bundle = new Bundle();
        status = null;
        if (!validAuth()) {
            status = validateUserPass(username, password);
        }
        if ( status == null ) {
            doUpload(bundle, hold);
        } else {
            hold.close();
            // tell the gui thread
            sendBundledMessage( status.ordinal(), bundle );
        }
    }

    /**
     * override base startDownload from {@link AbstractProgressApiRequest} - (but instead we perform an upload)
     * TODO: a misnomer, really
     * @param fragment the fragment from which the upload was started
     */
    @Override
    public void startDownload(final Fragment fragment) throws WiGLEAuthException {
        // download token if needed
        SharedPreferences prefs;
        if (null != fragment) {
            Activity a = fragment.getActivity();
            if (a != null) {
                prefs = fragment.getActivity().getSharedPreferences(
                        PreferenceKeys.SHARED_PREFS, 0);
            } else {
                prefs = null;
                Logging.error("Failed to get activity for non-null fragment - prefs access failed on upload.");
            }
        } else {
            prefs = context.getSharedPreferences(PreferenceKeys.SHARED_PREFS, 0);
        }
        if (prefs != null) {
            final boolean hasApiToken = TokenAccess.hasApiToken(prefs);
            final boolean beAnonymous = prefs.getBoolean(PreferenceKeys.PREF_BE_ANONYMOUS, false);
            final String authName = prefs.getString(PreferenceKeys.PREF_AUTHNAME, null);
            final String userName = prefs.getString(PreferenceKeys.PREF_USERNAME, null);
            final String userPass = prefs.getString(PreferenceKeys.PREF_PASSWORD, null);
            Logging.info("authName: " + authName);
            if ((!beAnonymous) && (authName == null || !hasApiToken) && (userName != null) && (userPass != null)) {
                Logging.info("No authName, going to request token");
                if (null != fragment) {
                    downloadTokenAndStart(fragment);
                }
            } else {
                start();
            }
        }
    }

    /**
     * upload guts. lifted from FileUploaderTask
     *
     * @throws InterruptedException if the upload is interrupted
     */
    private void doUpload(final Bundle bundle, final DbSemaphore.Hold uploadHold)
            throws InterruptedException {

        // ALIBI: uploadHold is kept until the server responds, so no clear or second upload starts meanwhile
        boolean sent = false;
        final Object[] fileFilename = new Object[2];
        try (final OutputStream fos = FileAccess.getOutputStream( context, bundle, fileFilename )) {
            final File file = (File) fileFilename[0];

            // write file
            ObservationUploader.CountStats countStats = new ObservationUploader.CountStats();
            long maxId = writeFile( fos, bundle, countStats );

            final Map<String,String> params = new HashMap<>();

            final SharedPreferences prefs = context.getSharedPreferences( PreferenceKeys.SHARED_PREFS, 0);
            if ( prefs.getBoolean(PreferenceKeys.PREF_DONATE, false) ) {
                params.put("donate","on");
            }
            final boolean beAnonymous = prefs.getBoolean(PreferenceKeys.PREF_BE_ANONYMOUS, false);
            final String authName = prefs.getString(PreferenceKeys.PREF_AUTHNAME, null);
            if (!beAnonymous && null == authName) {
                status = Status.BAD_LOGIN;
                sendBundledMessage(status.ordinal(), bundle);
                return;
            }

            // don't upload empty files (exceptions for ark and bob for testing)
            final String userName = prefs.getString(PreferenceKeys.PREF_USERNAME, null);
            if ( countStats.lineCount == 0 && ! "arkasha".equals(userName) &&
                    ! "bobzilla".equals(userName) ) {
                status = Status.EMPTY_FILE;
                sendBundledMessage(status.ordinal(), bundle);
                return;
            }
            Logging.info("preparing upload...");

            // show on the UI
            sendBundledMessage( Status.UPLOADING.ordinal(), bundle );

            // send file
            final String absolutePath = file.getAbsolutePath();

            Logging.info("authName: " + authName);

            if (beAnonymous) {
                Logging.info("anonymous upload");
            }

            final MainActivity.State s = MainActivity.getStaticState();
            if (null != s) {
                s.apiManager.upload(absolutePath, "file", params, getHandler(), new RequestCompletedListener<UploadReseponse, JSONObject>() {
                    @Override
                    public void onTaskCompleted() {
                        //TODO: any GUI items that need to take place here?
                    }

                    @Override
                    public void onTaskSucceeded(UploadReseponse response) {
                        try (DbSemaphore.Hold ignored = uploadHold) {
                            handleSuccess(response);
                        }
                    }

                    private void handleSuccess(final UploadReseponse response) {
                        Intent intent = new Intent();
                        if ( response != null && response.getSuccess() ) {
                            status = Status.SUCCESS;
                            final SharedPreferences.Editor editor = prefs.edit();
                            editor.putLong( PreferenceKeys.PREF_DB_MARKER, maxId );
                            if (!countStats.rowsCapped) {
                                editor.putLong( PreferenceKeys.PREF_MAX_DB, maxId );
                            }
                            editor.putLong( PreferenceKeys.PREF_NETS_UPLOADED, dbHelper.getNetworkCount() );
                            editor.apply();
                            final UploadReseponse.UploadResultsResponse uploadResults = response.getResults();
                            List<String> transIds = uploadResults.getTransids().stream()
                                    .map(UploadReseponse.UploadTransaction::getTransId)
                                    .collect(Collectors.toList());
                            if (!transIds.isEmpty()) {
                                final String transIdListStr = transIds.toString();
                                Logging.info("upload resulted in transIds: "+transIdListStr);
                                try {
                                    dbHelper.recordLocalUpload(transIds, countStats.firstId,
                                            countStats.firstId == null ? null : Long.valueOf(maxId));
                                } catch (final InterruptedException ex) {
                                    Logging.error("interrupted recording upload: " + transIdListStr, ex);
                                    Thread.currentThread().interrupt();
                                }
                                intent.putExtra(PreferenceKeys.PREF_MAX_DB, maxId);
                                intent.putExtra(PreferenceKeys.PREF_DB_MARKER, maxId);
                                intent.putExtra("transIds", transIdListStr);
                                intent.setAction(UPLOAD_COMPLETE_INTENT);
                                intent.setPackage(context.getPackageName());
                                //NB: we'll still update the DB marker if no transIDs were generated.
                                bundle.putString(BackgroundGuiHandler.TRANSIDS, transIdListStr);
                            } else {
                                Logging.warn("empty transIds on successful upload.");
                            }
                            //TODO: eventually learn about server-side donate=Y here
                        } else {
                            intent.setAction(UPLOAD_FAILED_INTENT);
                            status = Status.FAIL;
                        }
                        sendBundledMessage(status.ordinal(), bundle);
                        context.sendBroadcast(intent);
                    }

                    @Override
                    public void onTaskFailed(int httpStatus, JSONObject error) {
                        try (DbSemaphore.Hold ignored = uploadHold) {
                            handleFailure(httpStatus, error);
                        }
                    }

                    private void handleFailure(final int httpStatus, final JSONObject error) {
                        Intent intent = new Intent();
                        intent.setAction(UPLOAD_FAILED_INTENT);
                        status = Status.FAIL;
                        try {
                            if (null != error) {
                                final String e = error.getString("message");
                                Logging.error("onTaskFailed: " + e);
                                intent.putExtra("error", e);
                                status = Status.EXCEPTION;
                            } else if (httpStatus == 429) {
                                final String translated = context != null
                                        ? (context.getString(R.string.tab_uploads) + ": " + context.getString(R.string.status_too_many))
                                        : "Uploads: Too many within timeframe";
                                bundle.putString( BackgroundGuiHandler.ERROR, translated);
                            } else {
                                final String translated = context != null ? context.getString(R.string.no_wigle_conn): "Unable to connect.";
                                bundle.putString( BackgroundGuiHandler.ERROR, translated+" (data: " +
                                        (context != null ? WiGLEApiManager.hasDataConnection(context):"unknown")
                                        + ")");
                            }
                        } catch (JSONException e) {
                            throw new RuntimeException(e);
                        }
                        sendBundledMessage(status.ordinal(), bundle);
                        context.sendBroadcast(intent);
                    }
                });
                sent = true;
            }
        } catch ( final InterruptedException ex ) {
            Logging.info("ObservationUploader interrupted");
            throw ex;
        } catch (final ClosedByInterruptException | UnknownHostException | ConnectException | FileNotFoundException ex) {
            Logging.error( "Upload connection problem: " + ex, ex );
            status = Status.EXCEPTION;
            bundle.putString( BackgroundGuiHandler.ERROR, context.getString(R.string.no_wigle_conn) );
        } catch (final SSLException ex) {
            Logging.error( "Upload security problem: " + ex, ex );
            status = Status.EXCEPTION;
            bundle.putString( BackgroundGuiHandler.ERROR, context.getString(R.string.no_secure_wigle_conn) );
        } catch ( final IOException ex ) {
            Logging.error( "Upload io problem: " + ex, ex );
            status = Status.EXCEPTION;
            bundle.putString( BackgroundGuiHandler.ERROR, "io problem: " + ex );
        } catch ( final Exception ex ) {
            Logging.error( "Upload problem: " + ex, ex );
            MainActivity.writeError( this, ex, context, "Has data connection: " + WiGLEApiManager.hasDataConnection(context) );
            status = Status.EXCEPTION;
            bundle.putString( BackgroundGuiHandler.ERROR, "ex problem: " + ex );
        } finally {
            if (!sent) {
                uploadHold.close();
            }
        }
    }

    /**
     * Given a stream of observations, write a file.
     * (directly lifted from FileUploaderTask)
     * @return the Status of the write operation
     */
    public Status justWriteFile() {
        Status status = null;
        final ObservationUploader.CountStats countStats = new ObservationUploader.CountStats();
        final Bundle bundle = new Bundle();

        try {
            try (OutputStream fos = FileAccess.getOutputStream(context, bundle, new Object[2])) {
                writeFile(fos, bundle, countStats);
                // show on the UI
                status = Status.WRITE_SUCCESS;
                sendBundledMessage(status.ordinal(), bundle);
            }
        }
        catch ( InterruptedException ex ) {
            Logging.info("justWriteFile interrupted: " + ex);
        }
        catch ( IOException ex ) {
            Logging.error( "io problem: " + ex, ex );
            MainActivity.writeError( this, ex, context );
            status = Status.EXCEPTION;
            bundle.putString( BackgroundGuiHandler.ERROR, "io problem: " + ex );
        }
        catch ( final Exception ex ) {
            Logging.error( "ex problem: " + ex, ex );
            MainActivity.writeError( this, ex, context );
            status = Status.EXCEPTION;
            bundle.putString( BackgroundGuiHandler.ERROR, "ex problem: " + ex );
        }

        return status;
    }

    /**
     * (directly lifted from FileUploadTask)
     */
    private long writeFile( final OutputStream fos, final Bundle bundle,
                            final ObservationUploader.CountStats countStats ) throws IOException,
            PackageManager.NameNotFoundException, InterruptedException, DBException {

        final SharedPreferences prefs = context.getSharedPreferences( PreferenceKeys.SHARED_PREFS, 0);
        long maxId = prefs.getLong( PreferenceKeys.PREF_DB_MARKER, 0L );
        if ( writeEntireDb ) {
            maxId = 0;
        }
        else if ( writeRun ) {
            // max id at startup
            maxId = prefs.getLong( PreferenceKeys.PREF_MAX_DB, 0L );
        }
        Logging.info( "Writing file starting with observation id: " + maxId);
        final Cursor cursor = dbHelper.locationIterator( maxId );

        //noinspection
        try {
            return writeFileWithCursor( context, fos, bundle, countStats, cursor, prefs );
        } finally {
            fos.close();
            if (cursor != null) {
                cursor.close();
            }
        }
    }

    /**
     * Write a WiGLE CSV-formatted output file. Row count is capped at the server batch limit only for
     * incremental uploads; filesystem and whole-database exports write all matching rows.
     */
    private long writeFileWithCursor(final Context context, final OutputStream fos, final Bundle bundle,
                                     final ObservationUploader.CountStats countStats,
                                     final Cursor cursor, final SharedPreferences prefs ) throws IOException,
            PackageManager.NameNotFoundException, InterruptedException {
        long maxId = prefs.getLong( PreferenceKeys.PREF_DB_MARKER, 0L );

        final long start = System.currentTimeMillis();
        final SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        dateFormat.setTimeZone(TimeZone.getTimeZone("UTC"));
        countStats.lineCount = 0;
        countStats.rowsCapped = false;
        countStats.firstId = null;
        final long rowCap = limitFileForUpload ? FileUtility.maxRowsPerUpload() : Long.MAX_VALUE;
        final int cursorCount = cursor.getCount();
        final int total = (!limitFileForUpload || cursorCount <= rowCap) ? cursorCount : (int) rowCap;
        long fileWriteMillis = 0;
        long netMillis = 0;

        sendBundledMessage( Status.WRITING.ordinal(), bundle );

        final PackageManager pm = context.getPackageManager();
        final PackageInfo pi = pm.getPackageInfo(context.getPackageName(), 0);

        // print header
        final StringBuffer headerBuffer = new StringBuffer();
        //noinspection resource
        final CSVPrinter headerPrinter = new CSVPrinter(headerBuffer, CSV_FORMAT);
        headerPrinter.printRecord(
                "WigleWifi-1.6",
                "appRelease=" + BuildReleaseTag.tagVersionForExports(pi.versionName),
                "model=" + android.os.Build.MODEL,
                "release=" + android.os.Build.VERSION.RELEASE,
                "device=" + android.os.Build.DEVICE,
                "display=" + android.os.Build.DISPLAY,
                "board=" + android.os.Build.BOARD,
                "brand=" + android.os.Build.BRAND,
                "star=Sol", // assuming for now
                "body=3",
                "subBody=0"
        );
        headerBuffer.append(CSV_COLUMN_HEADERS).append(NEWLINE);
        final byte[] headerBytes = headerBuffer.toString().getBytes(StandardCharsets.UTF_8);
        fos.write( headerBytes );
        countStats.byteCount = headerBytes.length;
        // Logging.debug("headerBuffer: " + headerBuffer);

        // print body
        if ( total > 0 ) {
            ByteBuffer byteBuffer = ByteBuffer.allocate( 1024 ); // this ensures hasArray() is true
            CharBuffer charBuffer = CharBuffer.allocate( 1024 );
            //noinspection resource
            final CSVPrinter printer = new CSVPrinter(charBuffer, CSV_FORMAT);

            final CharsetEncoder encoder = StandardCharsets.UTF_8.newEncoder();
            // don't stop when a goofy character is found
            encoder.onUnmappableCharacter( CodingErrorAction.REPLACE );
            final NumberFormat numberFormat = NumberFormat.getNumberInstance( Locale.US );
            // no commas in the comma-separated file
            numberFormat.setGroupingUsed( false );
            if ( numberFormat instanceof DecimalFormat) {
                final DecimalFormat dc = (DecimalFormat) numberFormat;
                dc.setMaximumFractionDigits( 16 );
            }
            final StringBuffer stringBuffer = new StringBuffer();
            final FieldPosition fp = new FieldPosition(NumberFormat.INTEGER_FIELD);
            final Date date = new Date();

            // loop!
            for ( cursor.moveToFirst(); ! cursor.isAfterLast(); cursor.moveToNext() ) {
                if ( wasInterrupted() ) {
                    throw new InterruptedException( "we were interrupted" );
                }
                if ( limitFileForUpload && countStats.lineCount >= rowCap ) {
                    countStats.rowsCapped = true;
                    Logging.info("upload row cap (" + rowCap + ") reached; truncating batch. "
                            + "Total cursor rows: " + cursorCount + ", lastId written: " + maxId);
                    break;
                }
                // _id,bssid,level,lat,lon,time
                final long id = cursor.getLong(0);
                if ( id > maxId ) {
                    maxId = id;
                }
                final String bssid = cursor.getString(1);
                final long netStart = System.currentTimeMillis();
                final Network network = dbHelper.getNetwork( bssid );
                netMillis += System.currentTimeMillis() - netStart;
                if ( network == null ) {
                    // weird condition, skipping
                    Logging.error("network not in database: " + bssid );
                    continue;
                }

                countStats.lineCount++;
                if (countStats.firstId == null) {
                    countStats.firstId = id;
                }
                // ListActivity.debug("writing network: " + ssid );

                // reset the buffers
                charBuffer.clear();
                byteBuffer.clear();
                // fill in the line
                try {
                    // MAC
                    printer.print( network.getBssid() );
                    // SSID, can be unicode
                    printer.print( network.getSsid() );
                    // AuthMode
                    printer.print( network.getCapabilities() );
                    // FirstSeen
                    charBuffer.append( COMMA ); // prepend COMMA before any non-printer.prints
                    date.setTime( cursor.getLong(7) );
                    FileAccess.singleCopyDateFormat( dateFormat, stringBuffer, charBuffer, fp, date );
                    // Channel
                    charBuffer.append( COMMA );
                    final Integer channel = network.getChannel();
                    if ( channel != null ) {
                        FileAccess.singleCopyNumberFormat(numberFormat, stringBuffer, charBuffer, fp, channel);
                    }
                    // Frequency
                    charBuffer.append( COMMA );
                    final int frequency = network.getFrequency();
                    if ( frequency != 0 ) {
                        FileAccess.singleCopyNumberFormat(numberFormat, stringBuffer, charBuffer, fp, frequency);
                    }
                    // RSSI
                    charBuffer.append( COMMA );
                    FileAccess.singleCopyNumberFormat( numberFormat, stringBuffer, charBuffer, fp, cursor.getInt(2) );
                    // CurrentLatitude
                    charBuffer.append( COMMA );
                    FileAccess.singleCopyNumberFormat( numberFormat, stringBuffer, charBuffer, fp, cursor.getDouble(3) );
                    // CurrentLongitude
                    charBuffer.append( COMMA );
                    FileAccess.singleCopyNumberFormat( numberFormat, stringBuffer, charBuffer, fp, cursor.getDouble(4) );
                    // AltitudeMeters
                    charBuffer.append( COMMA );
                    FileAccess.singleCopyNumberFormat( numberFormat, stringBuffer, charBuffer, fp, cursor.getDouble(5) );
                    // AccuracyMeters
                    charBuffer.append( COMMA );
                    FileAccess.singleCopyNumberFormat( numberFormat, stringBuffer, charBuffer, fp, cursor.getDouble(6) );
                    // RCOIs
                    printer.print(network.getRcoisOrBlank());
                    // MfgrId
                    charBuffer.append( COMMA );
                    final int mfgrid = cursor.getInt(8);
                    if (mfgrid != 0) {
                        FileAccess.singleCopyNumberFormat( numberFormat, stringBuffer, charBuffer, fp, mfgrid );
                    }
                    // Type
                    printer.print( network.getType().name() );
                    // newline
                    printer.println();
                }
                catch ( BufferOverflowException ex ) {
                    Logging.info("buffer overflow: " + ex, ex );
                    // double the buffer
                    charBuffer = CharBuffer.allocate( charBuffer.capacity() * 2 );
                    byteBuffer = ByteBuffer.allocate( byteBuffer.capacity() * 2 );
                    // try again
                    cursor.moveToPrevious();
                    continue;
                }

                // tell the encoder to stop here and to start at the beginning
                charBuffer.flip();

                // do the encoding
                encoder.reset();
                encoder.encode( charBuffer, byteBuffer, true );
                try {
                    encoder.flush( byteBuffer );
                }
                catch ( IllegalStateException ex ) {
                    Logging.error("exception flushing: " + ex, ex);
                    continue;
                }

                // figure out where in the byteBuffer to stop
                final int end = byteBuffer.position();
                final int offset = byteBuffer.arrayOffset();
                // do the write
                final long writeStart = System.currentTimeMillis();
                fos.write(byteBuffer.array(), offset, end+offset );
                fileWriteMillis += System.currentTimeMillis() - writeStart;

                countStats.byteCount += end;

                // debug logging
                // byte[] dst = new byte[end];
                // System.arraycopy(byteBuffer.array(), offset, dst, 0, end);
                // final String out = new String(dst, StandardCharsets.UTF_8);
                // Logging.debug("bytes! " + out);

                // update UI
                final int percentDone = (countStats.lineCount * 1000) / total;
                sendPercentTimesTen( percentDone, bundle );
            }
        }

        Logging.info("wrote file in: " + (System.currentTimeMillis() - start) +
                "ms. fileWriteMillis: " + fileWriteMillis + " netmillis: " + netMillis );

        return maxId;
    }
}
