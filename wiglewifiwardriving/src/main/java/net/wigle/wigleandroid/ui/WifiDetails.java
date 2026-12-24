package net.wigle.wigleandroid.ui;

import android.content.Context;
import android.database.Cursor;
import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.StyleSpan;

import net.wigle.wigleandroid.R;
import net.wigle.wigleandroid.model.BeaconElements;

import java.util.ArrayList;
import java.util.List;

/**
 * Text for the details saved about a WiFi network, beyond what's in the network table
 */
public final class WifiDetails {
    private static final String SEPARATOR = " | ";

    /** by way of the latest scan, since a beacon that comes back keeps its old row */
    public static final String QUERY = "SELECT manufacturer, model_name, model_number, device_name, wifi_standard,"
            + " channel_width, spatial_streams, tx_power, pmf, country, ap_mld_mac, mesh_id,"
            + " (SELECT count(*) FROM wifi_neighbor n WHERE n.bssid = b.bssid)"
            + " FROM location l JOIN wifi_scan s ON s.location_id = l._id JOIN wifi_beacon b ON b._id = s.beacon_id"
            + " LEFT JOIN wifi_ap_info a ON a.bssid = b.bssid"
            + " WHERE l.bssid = ? ORDER BY l._id DESC LIMIT 1";

    private WifiDetails() {
    }

    /**
     * @param cursor a row of {@link #QUERY}
     * @return a line for each kind of detail we have
     */
    public static CharSequence format(final Context context, final Cursor cursor) {
        final SpannableStringBuilder text = new SpannableStringBuilder();
        addLine(text, context.getString(R.string.wifi_details_device), device(cursor.getString(0),
                cursor.getString(1), cursor.getString(2), cursor.getString(3)));

        final List<String> radio = new ArrayList<>();
        addIfPresent(radio, cursor.isNull(4) ? null : standard(cursor.getInt(4)));
        addIfPresent(radio, channelWidth(cursor.getInt(5)));
        if (!cursor.isNull(6)) {
            radio.add(context.getString(R.string.wifi_details_streams, cursor.getInt(6)));
        }
        if (!cursor.isNull(7)) {
            radio.add(cursor.getInt(7) + " dBm");
        }
        addIfPresent(radio, cursor.getString(9));
        addLine(text, context.getString(R.string.wifi_details_radio), String.join(SEPARATOR, radio));

        if (!cursor.isNull(8)) {
            addLine(text, context.getString(R.string.wifi_details_pmf), context.getString(pmf(cursor.getInt(8))));
        }
        addLine(text, context.getString(R.string.wifi_details_multi_link), cursor.getString(10));
        addLine(text, context.getString(R.string.wifi_details_mesh), cursor.getString(11));
        if (cursor.getInt(12) > 0) {
            addLine(text, context.getString(R.string.wifi_details_neighbors), Integer.toString(cursor.getInt(12)));
        }
        return text;
    }

    private static void addLine(final SpannableStringBuilder text, final String label, final String value) {
        if (value == null || value.isEmpty()) {
            return;
        }
        if (text.length() > 0) {
            text.append('\n');
        }
        final int start = text.length();
        text.append(label);
        text.setSpan(new StyleSpan(Typeface.BOLD), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.append(' ').append(value);
    }

    private static void addIfPresent(final List<String> values, final String value) {
        if (value != null && !value.isEmpty()) {
            values.add(value);
        }
    }

    /** access points often repeat themselves, as in a device name that starts with the model */
    static String device(final String... names) {
        final StringBuilder result = new StringBuilder();
        for (final String name : names) {
            if (name != null && !result.toString().contains(name)) {
                if (result.length() > 0) {
                    result.append(' ');
                }
                result.append(name);
            }
        }
        return result.toString();
    }

    /** ScanResult.WIFI_STANDARD constants */
    static String standard(final int standard) {
        switch (standard) {
            case 1:
                return "802.11a/b/g";
            case 4:
            case 5:
            case 6:
                return "WiFi " + standard;
            case 7:
                return "802.11ad";
            case 8:
                return "WiFi 7";
            default:
                return null;
        }
    }

    /** ScanResult.CHANNEL_WIDTH constants */
    static String channelWidth(final int width) {
        final String[] widths = {"20", "40", "80", "160", "80+80", "320"};
        return width >= 0 && width < widths.length ? widths[width] + " MHz" : null;
    }

    private static int pmf(final int pmf) {
        switch (pmf) {
            case BeaconElements.PMF_REQUIRED:
                return R.string.wifi_details_pmf_required;
            case BeaconElements.PMF_CAPABLE:
                return R.string.wifi_details_pmf_capable;
            default:
                return R.string.wifi_details_pmf_off;
        }
    }
}
