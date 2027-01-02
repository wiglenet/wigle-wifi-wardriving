package net.wigle.wigleandroid.db;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;
import android.net.wifi.ScanResult;

import net.wigle.wigleandroid.model.BeaconElements;
import net.wigle.wigleandroid.model.WifiScanDetail;
import net.wigle.wigleandroid.util.Logging;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Stores what Android reported in the scans behind location rows. Not thread-safe: database worker only.
 * <p>
 * An access point's beacon hardly changes, so it's stored once per version in wifi_beacon, and the raw
 * elements it's made of, which many access points have in common, once each in wifi_element.
 */
final class WifiScanWriter {
    /** one row per WiFi row of the location table observed here while details were being logged */
    static final String SCAN_TABLE = "wifi_scan";
    /** one row per distinct beacon from each access point */
    static final String BEACON_TABLE = "wifi_beacon";
    /** raw information elements, each starting with its id and length octets */
    static final String ELEMENT_TABLE = "wifi_element";
    /** access points that others say are nearby. Not observations: we may never have received them. */
    static final String NEIGHBOR_TABLE = "wifi_neighbor";
    /** the fullest description each access point has given of itself */
    static final String AP_INFO_TABLE = "wifi_ap_info";

    private static final String[] TABLES = {SCAN_TABLE, BEACON_TABLE, ELEMENT_TABLE, NEIGHBOR_TABLE, AP_INFO_TABLE};

    private static final String[] CREATE = {
            "create table if not exists " + SCAN_TABLE + " ( "
                    + "location_id integer primary key not null," // location._id
                    + "beacon_id integer not null," // wifi_beacon._id
                    + "timestamp integer not null," // microseconds since boot
                    + "changing_elements blob" // raw elements that can change with every beacon
                    + ")",
            // null where Android or the access point didn't say. See WifiScanDetail and BeaconElements.
            "create table if not exists " + BEACON_TABLE + " ( "
                    + "_id integer primary key not null,"
                    + "bssid text not null,"
                    + "hash integer not null," // WifiScanDetail.beaconHash()
                    + "ssid text,"
                    + "capabilities text,"
                    + "frequency integer not null,"
                    + "channel_width integer not null,"
                    + "center_freq0 integer not null,"
                    + "center_freq1 integer not null,"
                    + "operator_friendly_name text,"
                    + "venue_name text,"
                    + "passpoint integer not null,"
                    + "rtt_80211mc integer not null,"
                    + "wifi_standard integer,"
                    + "ap_mld_mac text,"
                    + "ap_mlo_link_id integer,"
                    + "affiliated_mlo_links text,"
                    + "security_types text,"
                    + "rtt_80211az_ntb integer,"
                    + "twt_responder integer,"
                    + "secure_he_ltf integer,"
                    + "ranging_frame_protection integer,"
                    + "country text,"
                    + "tx_power integer,"
                    + "spatial_streams integer,"
                    + "pmf integer,"
                    + "mesh_id text,"
                    + "elements blob" // wifi_element._ids in order, as varints: 7 bits per octet, low first, high bit if more
                    + ")",
            "create unique index if not exists idx_wifi_beacon_bssid_hash on " + BEACON_TABLE + "(bssid, hash)",
            "create table if not exists " + ELEMENT_TABLE + " ( "
                    + "_id integer primary key not null,"
                    + "data blob not null unique"
                    + ")",
            "create table if not exists " + NEIGHBOR_TABLE + " ( "
                    + "bssid text not null," // who said so
                    + "neighbor_bssid text not null,"
                    + "operating_class integer not null,"
                    + "channel integer not null,"
                    + "primary key (bssid, neighbor_bssid)"
                    + ") without rowid",
            "create table if not exists " + AP_INFO_TABLE + " ( "
                    + "bssid text primary key not null,"
                    + "manufacturer text,"
                    + "model_name text,"
                    + "model_number text,"
                    + "device_name text,"
                    + "uuid text"
                    + ") without rowid"
    };

    private static final int MAX_CACHED_BEACONS = 2048;
    private static final int MAX_CACHED_ELEMENTS = 4096;

    private final SQLiteDatabase db;
    private final SQLiteStatement insertScan;
    private final SQLiteStatement insertBeacon;
    private final SQLiteStatement insertElement;
    private final SQLiteStatement insertNeighbor;
    private final SQLiteStatement insertApInfo;
    private final SQLiteStatement updateApInfo;
    private final SQLiteStatement selectBeacon;

    /** beacon ids by bssid and hash */
    private final Map<String, Long> beaconIds = new LruMap<>(MAX_CACHED_BEACONS);
    private final Map<ByteBuffer, Long> elementIds = new LruMap<>(MAX_CACHED_ELEMENTS);
    /** the last access point details written, by bssid */
    private final Map<String, String> writtenApInfo = new LruMap<>(MAX_CACHED_BEACONS);

    static void createTables(final SQLiteDatabase db) {
        for (final String sql : CREATE) {
            db.execSQL(sql);
        }
    }

    static void dropTables(final SQLiteDatabase db) {
        for (final String table : TABLES) {
            db.execSQL("drop table if exists " + table);
        }
    }

    WifiScanWriter(final SQLiteDatabase db) {
        this.db = db;
        insertScan = db.compileStatement("INSERT OR REPLACE INTO " + SCAN_TABLE
                + " (location_id,beacon_id,timestamp,changing_elements) VALUES (?,?,?,?)");
        insertBeacon = db.compileStatement("INSERT INTO " + BEACON_TABLE
                + " (bssid,hash,ssid,capabilities,frequency,channel_width,center_freq0,center_freq1,"
                + "operator_friendly_name,venue_name,passpoint,rtt_80211mc,wifi_standard,ap_mld_mac,ap_mlo_link_id,"
                + "affiliated_mlo_links,security_types,rtt_80211az_ntb,twt_responder,secure_he_ltf,"
                + "ranging_frame_protection,country,tx_power,spatial_streams,pmf,mesh_id,elements)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)");
        insertElement = db.compileStatement("INSERT INTO " + ELEMENT_TABLE + " (data) VALUES (?)");
        insertNeighbor = db.compileStatement("INSERT OR REPLACE INTO " + NEIGHBOR_TABLE
                + " (bssid,neighbor_bssid,operating_class,channel) VALUES (?,?,?,?)");
        insertApInfo = db.compileStatement("INSERT OR IGNORE INTO " + AP_INFO_TABLE + " (bssid) VALUES (?)");
        updateApInfo = db.compileStatement("UPDATE " + AP_INFO_TABLE + " SET manufacturer = coalesce(?, manufacturer),"
                + " model_name = coalesce(?, model_name), model_number = coalesce(?, model_number),"
                + " device_name = coalesce(?, device_name), uuid = coalesce(?, uuid) WHERE bssid = ?");
        selectBeacon = db.compileStatement("SELECT coalesce((SELECT _id FROM " + BEACON_TABLE
                + " WHERE bssid = ? AND hash = ?), -1)");
    }

    void close() {
        for (final SQLiteStatement statement : new SQLiteStatement[]{insertScan, insertBeacon, insertElement,
                insertNeighbor, insertApInfo, updateApInfo, selectBeacon}) {
            statement.close();
        }
    }

    /** Must be called when a transaction is rolled back, or we'd refer to rows that no longer exist. */
    void forgetWritten() {
        beaconIds.clear();
        elementIds.clear();
        writtenApInfo.clear();
    }

    void write(final long locationId, final String bssid, final ScanResult scanResult) {
        final WifiScanDetail detail;
        try {
            detail = new WifiScanDetail(scanResult);
        } catch (final RuntimeException ex) {
            // ALIBI: a vendor's odd scan result shouldn't cost us the observation, or the rest of the batch
            Logging.warn("unable to read scan details: " + ex);
            return;
        }
        final long beaconId = beaconId(bssid, detail);
        writeApInfo(bssid, detail.elements.apInfo);

        insertScan.clearBindings();
        insertScan.bindLong(1, locationId);
        insertScan.bindLong(2, beaconId);
        insertScan.bindLong(3, detail.timestamp);
        bind(insertScan, 4, detail.elements.changing);
        insertScan.execute();
    }

    private long beaconId(final String bssid, final WifiScanDetail detail) {
        final long hash = detail.beaconHash();
        final String key = bssid + hash;
        final Long cached = beaconIds.get(key);
        if (cached != null) {
            return cached;
        }
        selectBeacon.bindString(1, bssid);
        selectBeacon.bindLong(2, hash);
        long id = selectBeacon.simpleQueryForLong();
        if (id == -1L) {
            id = insertBeacon(bssid, hash, detail);
            for (final BeaconElements.Neighbor neighbor : detail.elements.neighbors) {
                insertNeighbor.bindString(1, bssid);
                insertNeighbor.bindString(2, neighbor.bssid);
                insertNeighbor.bindLong(3, neighbor.operatingClass);
                insertNeighbor.bindLong(4, neighbor.channel);
                insertNeighbor.execute();
            }
        }
        beaconIds.put(key, id);
        return id;
    }

    private long insertBeacon(final String bssid, final long hash, final WifiScanDetail detail) {
        final BeaconElements elements = detail.elements;
        insertBeacon.clearBindings();
        insertBeacon.bindString(1, bssid);
        insertBeacon.bindLong(2, hash);
        bind(insertBeacon, 3, detail.ssid);
        bind(insertBeacon, 4, detail.capabilities);
        insertBeacon.bindLong(5, detail.frequency);
        insertBeacon.bindLong(6, detail.channelWidth);
        insertBeacon.bindLong(7, detail.centerFreq0);
        insertBeacon.bindLong(8, detail.centerFreq1);
        bind(insertBeacon, 9, detail.operatorFriendlyName);
        bind(insertBeacon, 10, detail.venueName);
        bind(insertBeacon, 11, detail.passpoint);
        bind(insertBeacon, 12, detail.rtt80211mc);
        bind(insertBeacon, 13, detail.wifiStandard);
        bind(insertBeacon, 14, detail.apMldMac);
        bind(insertBeacon, 15, detail.apMloLinkId);
        bind(insertBeacon, 16, detail.affiliatedMloLinks);
        bind(insertBeacon, 17, detail.securityTypes);
        bind(insertBeacon, 18, detail.rtt80211azNtb);
        bind(insertBeacon, 19, detail.twtResponder);
        bind(insertBeacon, 20, detail.secureHeLtf);
        bind(insertBeacon, 21, detail.rangingFrameProtection);
        bind(insertBeacon, 22, elements.country);
        bind(insertBeacon, 23, elements.txPower);
        bind(insertBeacon, 24, elements.spatialStreams);
        bind(insertBeacon, 25, elements.pmf);
        bind(insertBeacon, 26, elements.meshId);
        if (!elements.steady.isEmpty()) {
            final ByteArrayOutputStream ids = new ByteArrayOutputStream(elements.steady.size() * 2);
            for (final byte[] element : elements.steady) {
                writeVarint(ids, elementId(element));
            }
            insertBeacon.bindBlob(27, ids.toByteArray());
        }
        return insertBeacon.executeInsert();
    }

    private long elementId(final byte[] element) {
        final ByteBuffer key = ByteBuffer.wrap(element);
        final Long cached = elementIds.get(key);
        if (cached != null) {
            return cached;
        }
        long id = -1L;
        // blobs can't be query arguments, but a hex literal can be part of the query
        try (Cursor cursor = db.rawQuery("SELECT _id FROM " + ELEMENT_TABLE + " WHERE data = x'"
                + toHex(element) + "'", null)) {
            if (cursor.moveToFirst()) {
                id = cursor.getLong(0);
            }
        }
        if (id == -1L) {
            insertElement.bindBlob(1, element);
            id = insertElement.executeInsert();
        }
        elementIds.put(key, id);
        return id;
    }

    private void writeApInfo(final String bssid, final BeaconElements.ApInfo apInfo) {
        if (apInfo.isEmpty()) {
            return;
        }
        final String content = apInfo.manufacturer + '\0' + apInfo.modelName + '\0' + apInfo.modelNumber + '\0'
                + apInfo.deviceName + '\0' + apInfo.uuid;
        if (content.equals(writtenApInfo.get(bssid))) {
            return;
        }
        insertApInfo.bindString(1, bssid);
        insertApInfo.execute();
        updateApInfo.clearBindings();
        bind(updateApInfo, 1, apInfo.manufacturer);
        bind(updateApInfo, 2, apInfo.modelName);
        bind(updateApInfo, 3, apInfo.modelNumber);
        bind(updateApInfo, 4, apInfo.deviceName);
        bind(updateApInfo, 5, apInfo.uuid);
        updateApInfo.bindString(6, bssid);
        updateApInfo.execute();
        writtenApInfo.put(bssid, content);
    }

    private static void writeVarint(final ByteArrayOutputStream out, final long value) {
        long rest = value;
        while (rest > 0x7f) {
            out.write((int) (rest & 0x7f) | 0x80);
            rest >>>= 7;
        }
        out.write((int) rest);
    }

    private static String toHex(final byte[] data) {
        final String digits = "0123456789abcdef";
        final StringBuilder builder = new StringBuilder(data.length * 2);
        for (final byte b : data) {
            builder.append(digits.charAt((b >> 4) & 0x0f)).append(digits.charAt(b & 0x0f));
        }
        return builder.toString();
    }

    /** callers clear bindings first, so what isn't bound is null */
    private static void bind(final SQLiteStatement statement, final int index, final Object value) {
        if (value instanceof Boolean) {
            statement.bindLong(index, (Boolean) value ? 1L : 0L);
        } else if (value instanceof Integer) {
            statement.bindLong(index, (Integer) value);
        } else if (value instanceof byte[]) {
            statement.bindBlob(index, (byte[]) value);
        } else if (value != null) {
            statement.bindString(index, value.toString());
        }
    }

    private static final class LruMap<K, V> extends LinkedHashMap<K, V> {
        private final int maxSize;

        LruMap(final int maxSize) {
            super(16, 0.75f, true);
            this.maxSize = maxSize;
        }

        @Override
        protected boolean removeEldestEntry(final Map.Entry<K, V> eldest) {
            return size() > maxSize;
        }
    }
}
