package net.wigle.wigleandroid.background;

import android.location.Location;
import android.os.Bundle;

import androidx.fragment.app.FragmentActivity;

import net.wigle.wigleandroid.R;
import net.wigle.wigleandroid.WiGLEAuthException;
import net.wigle.wigleandroid.db.DBException;
import net.wigle.wigleandroid.db.DatabaseHelper;
import net.wigle.wigleandroid.db.DbSemaphore;
import net.wigle.wigleandroid.model.Network;
import net.wigle.wigleandroid.util.LocationCsv;
import net.wigle.wigleandroid.util.Logging;
import net.wigle.wigleandroid.util.NetworkCsv;
import net.wigle.wigleandroid.util.FileAccess;
import net.wigle.wigleandroid.util.FileUtility;
import net.wigle.wigleandroid.util.UrlConfig;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static net.wigle.wigleandroid.util.FileUtility.CSV_EXT;

/**
 * A CSV-upload grabber intended for re-import of CSV files
 * Created by arkasha on 01/25/20.
 */

public class CsvDownloader extends AbstractProgressApiRequest {
    private Status status;
    private final String transid;
    private boolean listenerNotified = false;
    /** transids being imported right now, so the same import isn't started twice */
    private static final Set<String> IMPORTING = ConcurrentHashMap.newKeySet();

    public CsvDownloader(final FragmentActivity context, final DatabaseHelper dbHelper,
                         final String transid, final ApiListener listener) {
        super(context, dbHelper, "CsvDL", transid+CSV_EXT, UrlConfig.CSV_TRANSID_URL_STEM+transid, false,
                true, true, false, AbstractApiRequest.REQUEST_GET, listener, true);
        this.transid = transid;
    }

    public static boolean isImporting(final String transid) {
        return IMPORTING.contains(transid);
    }

    @Override
    protected void subRun() throws IOException, InterruptedException, WiGLEAuthException {
        if (!IMPORTING.add(transid)) {
            Logging.warn("already importing " + transid);
            return;
        }
        status = Status.UNKNOWN;
        final Bundle bundle = new Bundle();
        sendBundledMessage( Status.DOWNLOADING.ordinal(), bundle );

        String result = null;
        DbSemaphore.Hold hold = null;
        try {
            result = doDownload(this.connectionMethod, true);
            writeSharefile(result, outputFileName + FileUtility.GZ_EXT);
            sendBundledMessage( Status.PARSING.ordinal(), bundle );
            final File compressed = FileUtility.getCsvGzFile(context, outputFileName+FileUtility.GZ_EXT);
            if (null != compressed) {
                // ALIBI: only once downloaded: the server may take a while, and nothing's been stored yet
                hold = tryAcquireDb(DbSemaphore.Kind.IMPORT);
                if (hold == null) {
                    return;
                }
                final Set<String> alreadyImported = previouslyImported(compressed);
                try (BufferedReader br = new BufferedReader(new InputStreamReader(
                        new GZIPInputStream(new FileInputStream(compressed)), StandardCharsets.UTF_8))) {
                    String line;
                    boolean headerOneChecked = false;
                    boolean headerTwoChecked = false;
                    //TODO: losing newlines here somehow? \n\r v. \n?
                    int addedNetworks = 0;
                    int failedLines = 0;
                    while((line =br.readLine())!=null)

                    {
                        if (wasInterrupted()) {
                            // ALIBI: stays in progress, so it can be retried
                            throw new InterruptedException("CSV import cancelled: " + transid);
                        }
                        if (!headerOneChecked) {
                            //TODO: version checks belong here
                            //DEBUG: MainActivity.info("Giving Header One a pass");
                            //DEBUG: MainActivity.error(line);
                            headerOneChecked = true;
                        } else if (!headerTwoChecked) {
                            //ALIBI: the server vends per-transaction CSV in WigleWifi-1.4 format, which is
                            // not the format the app uploads; check against the format the parsers read.
                            if (NetworkCsv.isSupportedColumnHeader(line)) {
                                //DEBUG:
                                Logging.info("header validated - WiGLE CSV.");
                                headerTwoChecked = true;
                                // ALIBI: anything short of finished stays in progress, so it can be retried
                                dbHelper.recordImportStarted(transid);
                            } else {
                                Logging.error("CSV header check failed, not importing: " + line);
                                bundle.putString(BackgroundGuiHandler.ERROR, context.getString(R.string.dl_failed));
                                sendBundledMessage( Status.FAIL.ordinal(), bundle );
                                return;
                            }
                        } else if (!line.trim().isEmpty()) {
                            try {
                                Network network = NetworkCsv.fromWiGLEWirelessCsvLine(line);
                                Location location = LocationCsv.fromWiGLEWirelessCsvLine(line);
                                if (!alreadyImported.contains(DatabaseHelper.observationKey(network.getBssid(),
                                        network.getLevel(), location.getLatitude(), location.getLongitude(),
                                        location.getTime()))) {
                                    dbHelper.blockingAddExternalObservation(network, location, true);
                                }
                                // counting those we already had: it's the file's total that's reported
                                addedNetworks++;
                            } catch (InterruptedException ex) {
                                throw ex;
                            } catch (Exception ex) {
                                failedLines++;
                                Logging.error("Failed to insert external network: " + line, ex);
                            }
                        }
                    }
                    final boolean finished = headerTwoChecked && isComplete(addedNetworks, failedLines);
                    if (finished) {
                        dbHelper.recordImportFinished(transid);
                    }
                    Logging.info("file "+outputFileName +" added "+addedNetworks +" networks to DB, "
                            + failedLines + " lines failed.");

                    final JSONObject json = new JSONObject("{success: " + finished + ", file:\"" +
                            FileUtility.getCsvGzFile(context, outputFileName + FileUtility.GZ_EXT) + "\", added: " + addedNetworks + "}");
                    //ALIBI: HACK: adding the new count into the filename to avoid completely re-writing the result dialog.
                    bundle.putString(BackgroundGuiHandler.FILENAME,outputFileName+"\n +"+addedNetworks );

                    if (!finished) {
                        bundle.putString(BackgroundGuiHandler.ERROR, context.getString(R.string.dl_failed));
                    }
                    sendBundledMessage(finished ? Status.SUCCESS.ordinal() : Status.FAIL.ordinal(), bundle);
                    listenerNotified = true;
                    listener.requestComplete(json,false);
                }
            } else {
                bundle.putString(BackgroundGuiHandler.ERROR, context.getString(R.string.dl_failed));
                sendBundledMessage( Status.FAIL.ordinal(), bundle );
            }

        } catch (final WiGLEAuthException waex) {
            // ALIBI: allow auth exception through
            bundle.putString(BackgroundGuiHandler.ERROR, context.getString(R.string.status_login_fail));
            sendBundledMessage( Status.FAIL.ordinal(), bundle );
            throw waex;
        } catch (final JSONException ex) {
            bundle.putString(BackgroundGuiHandler.ERROR, context.getString(R.string.dl_failed));
            sendBundledMessage( Status.FAIL.ordinal(), bundle );
            Logging.error("ex: " + ex + " result: " + result, ex);
        } catch (final Exception e) {
            bundle.putString(BackgroundGuiHandler.ERROR, context.getString(R.string.dl_failed));
            sendBundledMessage( Status.FAIL.ordinal(), bundle );
            Logging.error("ex: " + e + " result: " + result +" file: " +outputFileName , e);
        } finally {
            if (hold != null) {
                hold.close();
            }
            IMPORTING.remove(transid);
            if (!listenerNotified) {
                // ALIBI: the uploads list's buttons stay disabled until it hears back
                listener.requestComplete(new JSONObject(), false);
            }
        }
    }

    /** allow a few bad lines: they'd fail again on every retry, so the import could never complete */
    static boolean isComplete(final int added, final int failed) {
        return failed == 0 || (added > 0 && failed <= Math.max(1, (added + failed) / 100));
    }

    /**
     * @return what's already stored from an earlier, unfinished attempt at this import, if there was one
     */
    private Set<String> previouslyImported(final File compressed) throws IOException, DBException {
        final DatabaseHelper.UploadRecord record =
                dbHelper.getUploadRecords(Collections.singleton(transid)).get(transid);
        if (record == null || record.importState != DatabaseHelper.IMPORT_STATE_IN_PROGRESS) {
            return Collections.emptySet();
        }
        long from = Long.MAX_VALUE;
        long to = Long.MIN_VALUE;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                new GZIPInputStream(new FileInputStream(compressed)), StandardCharsets.UTF_8))) {
            // skip the headers
            br.readLine();
            br.readLine();
            String line;
            while ((line = br.readLine()) != null) {
                try {
                    final long time = LocationCsv.fromWiGLEWirelessCsvLine(line).getTime();
                    from = Math.min(from, time);
                    to = Math.max(to, time);
                } catch (final RuntimeException ex) {
                    // unparseable: counted and logged when the import reaches it
                }
            }
        }
        return from > to ? Collections.emptySet() : dbHelper.getExternalObservationKeys(from, to);
    }

    /**
     * Compress string data to a file accessible for Intent-based share or view. Written elsewhere and
     * moved into place, so there's never a partial file there, or an uncompressed one to clean up.
     * @param result the result of the operation
     * @param filename the filename to write
     * @throws IOException on failure to write; any existing file is left as it was
     */
    private void writeSharefile(final String result, final String filename) throws IOException {
        if (result == null || result.isEmpty()) {
            throw new IOException("nothing downloaded for " + filename);
        }
        final File temp = new File(context.getCacheDir(), filename + ".tmp");
        final File destination = new File(FileUtility.getUploadFilePath(context), filename);
        try {
            try (FileOutputStream fos = new FileOutputStream(temp);
                 GZIPOutputStream out = new GZIPOutputStream(fos)) {
                FileAccess.writeFos(out, result);
            }
            if (!temp.renameTo(destination)) {
                throw new IOException("unable to move " + temp + " to " + destination);
            }
        } finally {
            // gone already, if it was moved
            if (temp.exists() && !temp.delete()) {
                Logging.warn("unable to delete " + temp);
            }
        }
    }
}
