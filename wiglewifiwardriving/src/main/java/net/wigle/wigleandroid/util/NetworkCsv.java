package net.wigle.wigleandroid.util;

import net.wigle.wigleandroid.model.Network;
import net.wigle.wigleandroid.model.NetworkType;

/**
 * Map a CSV string array to a Network object
 */
public class NetworkCsv {
    /**
     * Column header of the WigleWifi-1.4 CSV format, as vended by the server's per-transaction
     * CSV download. Deliberately separate from the app's own upload format (see
     * ObservationUploader.CSV_COLUMN_HEADERS), which has more columns.
     */
    public static final String CSV_1_4_COLUMN_HEADERS =
            "MAC,SSID,AuthMode,FirstSeen,Channel,RSSI,CurrentLatitude,CurrentLongitude,AltitudeMeters,AccuracyMeters,Type";

    private static final int CSV_1_4_COLUMN_COUNT = 11;

    /**
     * @param line the column-header line (second line) of a WiGLE CSV file
     * @return true if this parser can read files with that header
     */
    public static boolean isSupportedColumnHeader(final String line) {
        return line != null && line.trim().equals(CSV_1_4_COLUMN_HEADERS);
    }

    public static Network fromWiGLEWirelessCsvLine(final String csvLine) {

        //"MAC,SSID,AuthMode,FirstSeen,Channel,RSSI,CurrentLatitude,CurrentLongitude,AltitudeMeters,AccuracyMeters,Type

        String[] parsed = CsvUtil.lineToArray(csvLine);
        if (parsed.length < CSV_1_4_COLUMN_COUNT) {
            throw new IllegalArgumentException("expected " + CSV_1_4_COLUMN_COUNT + " columns, got " + parsed.length);
        }
        final NetworkType type = NetworkType.valueOf(parsed[10]);
        // ALIBI: non-WiFi rows may have a blank channel
        Integer frequency = intOrZero(parsed[4]);
        if (NetworkType.WIFI.equals(type)) {
            // ALIBI: 1.4 has no frequency column; 6GHz channel numbers alias 2.4GHz ones, so the
            // band is a best guess. Unknown channels become frequency 0 (no channel).
            frequency = frequency > 0
                    ? Network.frequencyMHzForWiFiChannel(frequency, Network.NetworkBand.UNDEFINED)
                    : null; // channel 0/blank would otherwise map to 2407MHz
            if (null == frequency) {
                frequency = 0;
            }
        }
        //TODO: verify this conversion
        Double level = parsed[5].trim().isEmpty() ? 0d : Double.parseDouble(parsed[5]);
        return new Network(parsed[0], parsed[1], frequency,
                parsed[2], level.intValue(), type);
    }

    private static int intOrZero(final String value) {
        final String trimmed = value == null ? "" : value.trim();
        return trimmed.isEmpty() ? 0 : Integer.parseInt(trimmed);
    }
}
