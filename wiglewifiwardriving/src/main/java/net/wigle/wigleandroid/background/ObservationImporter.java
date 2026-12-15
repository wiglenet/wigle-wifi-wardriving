package net.wigle.wigleandroid.background;

import android.location.Location;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;
import androidx.fragment.app.FragmentActivity;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.MappingJsonFactory;

import net.wigle.wigleandroid.db.DatabaseHelper;
import net.wigle.wigleandroid.db.DbSemaphore;
import net.wigle.wigleandroid.ListFragment;
import net.wigle.wigleandroid.WiGLEAuthException;
import net.wigle.wigleandroid.model.Network;
import net.wigle.wigleandroid.model.NetworkType;
import net.wigle.wigleandroid.util.Logging;
import net.wigle.wigleandroid.util.UrlConfig;


import java.io.BufferedReader;
import java.io.IOException;

/**
 * Use the ApiDL infra to get points from the v2 API
 * Created by arkasha on 1/28/17.
 */
public class ObservationImporter extends AbstractProgressApiRequest {

    private Status status;
    @Nullable
    private final Runnable onImportSuccessMainThread;
    // another job had the database: tryAcquireDb has told the user
    private boolean refused = false;

    public ObservationImporter(final FragmentActivity context,
                               final DatabaseHelper dbHelper, final ApiListener listener) {
        this(context, dbHelper, listener, null);
    }

    public ObservationImporter(final FragmentActivity context,
                               final DatabaseHelper dbHelper, final ApiListener listener,
                               @Nullable final Runnable onImportSuccessMainThread) {
        super(context, dbHelper, "HttpDL", "observed-cache.json", UrlConfig.OBSERVED_URL, false,
                true, true, false,
                AbstractApiRequest.REQUEST_GET, listener, true);
        this.onImportSuccessMainThread = onImportSuccessMainThread;
    }

    @Override
    protected void subRun() throws IOException, InterruptedException {
        status = Status.UNKNOWN;
        final Bundle bundle = new Bundle();
        sendBundledMessage( Status.DOWNLOADING.ordinal(), bundle );

        String result = null;
        try {
            result = doDownload(this.connectionMethod);
        } catch (InterruptedException e) {
            e.printStackTrace();
            status = Status.EXCEPTION;
            bundle.putString(BackgroundGuiHandler.ERROR, "Connection problem: " + e);
        } catch (final Exception e) {
            e.printStackTrace();
            status = Status.EXCEPTION;
            bundle.putString(BackgroundGuiHandler.ERROR, "ERROR: " + e + " (from " + e.getCause()+")");
        } finally {
            Logging.info("User observed download result: "+result);
            if (!refused) {
                // otherwise the user's already been told
                sendBundledMessage(status.ordinal(), bundle);
            }
        }
    }

    @Override
    protected String getResultString(final BufferedReader reader, final boolean preserveNewlines) throws IOException, InterruptedException {
        Bundle bundle = new Bundle();
        DbSemaphore.Hold hold = null;
        try {
            JsonFactory f = new MappingJsonFactory();
            JsonParser jp = f.createParser(reader);
            JsonToken current;
            current = jp.nextToken();
            if (current != JsonToken.START_OBJECT) {
                System.out.println("Error: root should be object: quiting.");
                return null;
            }
            int total = 0;
            while (jp.nextToken() != JsonToken.END_OBJECT) {
                String fieldName = jp.getCurrentName();
                current = jp.nextToken();
                switch (fieldName) {
                    case "success":
                        if (current.isBoolean()) {
                            if (current == JsonToken.VALUE_TRUE) {
                                Logging.info("successful load");
                            } else {
                                Logging.error("MyObserved success: false");
                                status = Status.EXCEPTION;
                                bundle.putString(BackgroundGuiHandler.ERROR, "ERROR: success: false");
                            }
                        }
                        break;
                    case "count":
                        total = jp.getIntValue();
                        Logging.info("received " + total + " observations");
                        if (total > 0) {
                            status = Status.SUCCESS;
                        }
                        break;
                    case "results":
                        if (current == JsonToken.START_ARRAY) {
                            // ALIBI: taken only now, so the slot isn't held while waiting on the server
                            hold = tryAcquireDb(DbSemaphore.Kind.IMPORT);
                            if (hold == null) {
                                refused = true;
                                status = Status.FAIL;
                                return status.toString();
                            }
                            // For each of the records in the array
                            int i = 0;
                            while (jp.nextToken() != JsonToken.END_ARRAY) {
                                if (wasInterrupted()) {
                                    throw new InterruptedException("import observed cancelled");
                                }
                                String netId = jp.getValueAsString();
                                //DEBUG: MainActivity.info(netId);
                                final String ssid = "";
                                final int frequency = 0;
                                final String capabilities = "";
                                final int level = 0;
                                final Network network = new Network(netId, ssid, frequency,
                                        capabilities, level, NetworkType.WIFI);
                                final Location location = new Location("wigle");
                                final boolean newForRun = true;
                                ListFragment.lameStatic.dbHelper.blockingAddExternalObservation(
                                        network, location, newForRun);

                                if ((i % 1000) == 0) {
                                    Logging.info("lineCount: " + i + " of " + total);
                                }
                                if (total == 0) {
                                    total = 1;
                                }
                                final int percentDone = (i * 1000) / total;
                                sendPercentTimesTen(percentDone, bundle);
                                i++;
                            }
                        } else {
                            System.out.println("Error: records should be an array: skipping.");
                            jp.skipChildren();
                        }
                        break;
                    default:
                        System.out.println("Unprocessed property: " + fieldName);
                        jp.skipChildren();
                        break;
                }
            }
        } catch (InterruptedException e) {
            e.printStackTrace();
            status = Status.EXCEPTION;
            bundle.putString(BackgroundGuiHandler.ERROR, "Connection problem: " + e);
            throw e;
        } catch (Exception e) {
            e.printStackTrace();
            status = Status.EXCEPTION;
            bundle.putString(BackgroundGuiHandler.ERROR, "ERROR: " + e + " (from " + e.getCause() + ")");
            return status.toString();
        } finally {
            if (hold != null) {
                hold.close();
            }
            if (status == null) {
                status = Status.FAIL;
            }

            try {
                listener.requestComplete(null, false);
            } catch (WiGLEAuthException waex) {
                Logging.error("Unable to download data - authorization failed");
                status = Status.BAD_LOGIN;
            }
            if (onImportSuccessMainThread != null && Status.SUCCESS.equals(status)) {
                new Handler(Looper.getMainLooper()).post(onImportSuccessMainThread);
            }
        }
        return status.toString();
    }

}
