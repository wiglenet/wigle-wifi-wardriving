package net.wigle.wigleandroid.listener;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.location.Location;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.telephony.CellIdentityCdma;
import android.telephony.CellIdentityNr;
import android.telephony.CellInfo;
import android.telephony.CellInfoCdma;
import android.telephony.CellInfoGsm;
import android.telephony.CellInfoLte;
import android.telephony.CellInfoNr;
import android.telephony.CellInfoWcdma;
import android.telephony.CellLocation;
import android.telephony.CellSignalStrength;
import android.telephony.CellSignalStrengthCdma;
import android.telephony.CellSignalStrengthGsm;
import android.telephony.CellSignalStrengthLte;
import android.telephony.CellSignalStrengthWcdma;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.telephony.cdma.CdmaCellLocation;
import android.telephony.gsm.GsmCellLocation;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;

import net.wigle.wigleandroid.FilterMatcher;
import net.wigle.wigleandroid.ListFragment;
import net.wigle.wigleandroid.MainActivity;
import net.wigle.wigleandroid.db.DatabaseHelper;
import net.wigle.wigleandroid.model.ConcurrentLinkedHashMap;
import net.wigle.wigleandroid.model.GsmOperator;
import net.wigle.wigleandroid.model.GsmOperatorException;
import net.wigle.wigleandroid.model.LatLng;
import net.wigle.wigleandroid.model.Network;
import net.wigle.wigleandroid.model.NetworkType;
import net.wigle.wigleandroid.ui.NetworkListUtil;
import net.wigle.wigleandroid.ui.SetNetworkListAdapter;
import net.wigle.wigleandroid.util.CellNetworkLegend;
import net.wigle.wigleandroid.util.Logging;
import net.wigle.wigleandroid.util.PreferenceKeys;
import net.wigle.wigleandroid.util.ScanUtil;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Handles cellular network scanning and logging on its own timer, using the same period settings
 * as WifiReceiver. Refactored out of WiFiReceiver.
 * @author bobzilla, arkasha
 */
public class CellReceiver {
    public static final int CELL_MIN_STRENGTH = -113;

    /**
     * data transfer object from binder-call laden background processing
     */
    private static class RawCellData {
        final List<CellInfo> cellInfo;
        final CellLocation cellLocation;

        final String networkOperator;

        final String networkOperatorName;

        final int networkTypeId;

        final String networkCountryIso;

        RawCellData(final List<CellInfo> cellInfo, final CellLocation cellLocation, final String networkOperator, final String networkOperatorName, final int networkTypeId, final String networkCountryIso) {
            this.cellInfo = cellInfo;
            this.cellLocation = cellLocation;
            this.networkOperator = networkOperator;
            this.networkOperatorName = networkOperatorName;
            this.networkTypeId = networkTypeId;
            this.networkCountryIso = networkCountryIso;
        }
    }

    private MainActivity mainActivity;
    private final DatabaseHelper dbHelper;
    private final ExecutorService cellExecutor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Handler cellTimer;
    private SetNetworkListAdapter listAdapter;
    private final Set<String> runCells = new HashSet<>();

    public CellReceiver(final MainActivity mainActivity, final DatabaseHelper dbHelper, final Context context) {
        this.mainActivity = mainActivity;
        this.dbHelper = dbHelper;
    }

    public void setListAdapter(final SetNetworkListAdapter listAdapter) {
        this.listAdapter = listAdapter;
    }

    /**
     * scan period access
     */
    public long getScanPeriod() {
        if (mainActivity == null) {
            return MainActivity.SCAN_DEFAULT;
        }
        final android.content.SharedPreferences prefs = mainActivity.getSharedPreferences(PreferenceKeys.SHARED_PREFS, 0);
        Location location = null;
        final GNSSListener gpsListener = mainActivity.getGPSListener();
        if (gpsListener != null) {
            location = gpsListener.getCurrentLocation();
        }
        return ScanUtil.getWifiScanPeriod(prefs, location);
    }

    public void setupCellTimer(final boolean delayFirstScan) {
        Logging.info("create cell timer");
        if (cellTimer == null) {
            cellTimer = new Handler();
            final Runnable mUpdateTimeTask = new Runnable() {
                @Override
                public void run() {
                    if (mainActivity != null && !mainActivity.isFinishing() && mainActivity.isScanning()) {
                        doCellScan();
                        long period = getScanPeriod();
                        if (period == 0L) {
                            period = MainActivity.SCAN_DEFAULT;
                        }
                        cellTimer.postDelayed(this, period);
                    } else {
                        Logging.info("cell timer: finishing or not scanning");
                    }
                }
            };
            cellTimer.removeCallbacks(mUpdateTimeTask);
            cellTimer.postDelayed(mUpdateTimeTask, delayFirstScan ? 500 : 100);
            if (!delayFirstScan) {
                doCellScan();
            }
        }
    }

    public void stopCellTimer() {
        if (cellTimer != null) {
            cellTimer.removeCallbacksAndMessages(null);
            cellTimer = null;
        }
    }

    private void doCellScan() {
        if (mainActivity == null || !mainActivity.isScanning()) {
            return;
        }
        final GNSSListener gpsListener = mainActivity.getGPSListener();
        final SharedPreferences prefs = mainActivity.getSharedPreferences(PreferenceKeys.SHARED_PREFS, 0);
        Location location = null;
        if (gpsListener != null) {
            location = gpsListener.checkGetLocation(prefs);
        }
        final Location loc = location;
        final Context ctx = mainActivity;

        final Set<String> scanCells = new HashSet<>();
        cellExecutor.execute(() -> collectRawCellData(ctx, raw -> mainHandler.post(() -> {
            if (mainActivity == null || mainActivity.isFinishing()) {
                return;
            }
            final Map<String, Network> cellNetworks = processCellData(raw, loc);
            scanCells.addAll(cellNetworks.keySet());
            ListFragment.lameStatic.runCells = runCells.size();
            ListFragment.lameStatic.newCells = dbHelper.getNewCellCount();
            ListFragment.lameStatic.currCells = scanCells.size();
            ListFragment.lameStatic.currNets = ListFragment.lameStatic.currWifi + ListFragment.lameStatic.currCells;
            final boolean showCurrent = prefs.getBoolean(PreferenceKeys.PREF_SHOW_CURRENT, true);
            if (showCurrent && listAdapter != null) {
                final java.util.regex.Matcher ssidMatcher = FilterMatcher.getSsidFilterMatcher(prefs, PreferenceKeys.FILTER_PREF_PREFIX);
                final java.util.regex.Matcher bssidMatcher = mainActivity.getBssidFilterMatcher(PreferenceKeys.PREF_EXCLUDE_DISPLAY_ADDRS);
                for (Network cellNetwork : cellNetworks.values()) {
                    if (cellNetwork != null && FilterMatcher.isOk(ssidMatcher, bssidMatcher, prefs, PreferenceKeys.FILTER_PREF_PREFIX, cellNetwork)) {
                        listAdapter.addCell(cellNetwork);
                    }
                }
            }
            NetworkListUtil.sort(prefs, listAdapter);
            mainActivity.setNetCountUI();
        })));
    }

    // NB Called once per SIM on Q+ (to get all the cells)
    private interface RawCellCallback {
        void onRaw(RawCellData raw);
    }

    /**
     * Binder-call — do not perform on the main thread. On Q+ this requests a modem
     * refresh for each active SIM; older APIs (and request failures) read the cached {@code getAllCellInfo}.
     */
    private void collectRawCellData(final Context context, final RawCellCallback callback) {
        if (context == null) {
            callback.onRaw(emptyRaw());
            return;
        }
        final TelephonyManager tele = (TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE);
        if (tele == null) {
            callback.onRaw(emptyRaw());
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // requestCellInfoUpdate only covers one subscription, unlike getAllCellInfo
            for (final TelephonyManager sim : getSimManagers(context, tele)) {
                requestCellUpdate(sim, callback);
            }
        } else {
            callback.onRaw(readCachedCellData(tele));
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    @SuppressLint("MissingPermission")
    private void requestCellUpdate(final TelephonyManager sim, final RawCellCallback callback) {
        try {
            sim.requestCellInfoUpdate(cellExecutor, new TelephonyManager.CellInfoCallback() {
                @Override
                public void onCellInfo(@NonNull final List<CellInfo> cellInfo) {
                    callback.onRaw(snapshotRaw(sim, cellInfo, null));
                }

                @Override
                public void onError(final int errorCode, final Throwable detail) {
                    Logging.warn("requestCellInfoUpdate error " + errorCode
                            + (detail != null ? ": " + detail : ""));
                    callback.onRaw(readCachedCellData(sim));
                }
            });
        } catch (final Exception ex) {
            Logging.warn("requestCellInfoUpdate failed, using cache: ", ex);
            callback.onRaw(readCachedCellData(sim));
        }
    }

    /**
     * @return a TelephonyManager for each active SIM, or just the default one if they can't be listed
     */
    @SuppressLint("MissingPermission")
    private static List<TelephonyManager> getSimManagers(final Context context, final TelephonyManager tele) {
        final List<TelephonyManager> sims = new ArrayList<>();
        try {
            final SubscriptionManager subscriptions =
                    (SubscriptionManager) context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE);
            final List<SubscriptionInfo> active =
                    subscriptions == null ? null : subscriptions.getActiveSubscriptionInfoList();
            if (active != null) {
                for (final SubscriptionInfo info : active) {
                    sims.add(tele.createForSubscriptionId(info.getSubscriptionId()));
                }
            }
        } catch (final Exception ex) {
            // needs READ_PHONE_STATE, which can be denied
            Logging.warn("unable to list SIMs, using the default: " + ex);
        }
        return sims.isEmpty() ? Collections.singletonList(tele) : sims;
    }

    private static RawCellData emptyRaw() {
        return new RawCellData(null, null, null, null, -1, null);
    }

    @SuppressLint("MissingPermission")
    private static RawCellData readCachedCellData(final TelephonyManager tele) {
        try {
            final List<CellInfo> infos = tele.getAllCellInfo();
            CellLocation cellLocation = null;
            if (infos == null && Build.VERSION.SDK_INT < 26) {
                cellLocation = tele.getCellLocation();
            }
            return snapshotRaw(tele, infos, cellLocation);
        } catch (final SecurityException sex) {
            Logging.warn("unable to scan cells due to permission issue: ", sex);
            return emptyRaw();
        } catch (final NullPointerException ex) {
            Logging.warn("NPE on cell scan: ", ex);
            return emptyRaw();
        }
    }

    @SuppressLint("MissingPermission")
    private static RawCellData snapshotRaw(final TelephonyManager tele, final List<CellInfo> infos,
            final CellLocation cellLocation) {
        try {
            return new RawCellData(infos, cellLocation, tele.getNetworkOperator(), tele.getNetworkOperatorName(),
                    tele.getNetworkType(), tele.getNetworkCountryIso());
        } catch (final SecurityException sex) {
            Logging.warn("unable to read operator for cell scan: ", sex);
            return new RawCellData(infos, cellLocation, null, null, -1, null);
        }
    }

    /**
     * handle a RawCellData result - main thread safe.
     * @param raw the raw data from the getRawCellData call
     * @param location current location (from MainActivity)
     * @return a Map of Network objects indexed by "BSSID" (cell op_lac_cid or system_net_bss for cdma)
     */
    private Map<String, Network> processCellData(final RawCellData raw, final Location location) {
        Map<String, Network> networks = new HashMap<>();
        if (mainActivity == null || raw == null) {
            return networks;
        }
        final List<CellInfo> infos = raw.cellInfo;
        if (infos != null) {
            for (final CellInfo cell : infos) {
                try {
                    final Network network = handleSingleCellInfo(cell, raw.networkOperator, location);
                    if (network != null) {
                        networks.put(network.getBssid(), network);
                    }
                } catch (final Exception ex) {
                    Logging.warn("skipping cell: " + ex, ex);
                }
            }
        } else if (raw.cellLocation != null) {
            try {
                final Network currentNetwork = handleSingleCellLocation(raw.cellLocation, raw.networkOperator,
                        raw.networkOperatorName, raw.networkTypeId, raw.networkCountryIso, location);
                if (currentNetwork != null) {
                    networks.put(currentNetwork.getBssid(), currentNetwork);
                }
            } catch (final Exception ex) {
                Logging.warn("skipping cell location: " + ex, ex);
            }
        }
        return networks;
    }

    private Network handleSingleCellInfo(final CellInfo cellInfo, final String networkOperator, final Location location) {
        if (cellInfo == null) {
            return null;
        }
        if (MainActivity.DEBUG_CELL_DATA) {
            Logging.info("cell: " + cellInfo + " class: " + cellInfo.getClass().getCanonicalName());
        }
        try {
            switch (cellInfo.getClass().getSimpleName()) {
                case "CellInfoCdma":
                    return handleSingleCdmaInfo((CellInfoCdma) cellInfo, networkOperator, location);
                case "CellInfoGsm": {
                    GsmOperator g = new GsmOperator(((CellInfoGsm) cellInfo).getCellIdentity());
                    CellSignalStrengthGsm cellStrengthG = ((CellInfoGsm) cellInfo).getCellSignalStrength();
                    return addOrUpdateCell(g.getOperatorKeyString(), g.getOperatorString(), g.getXfcn(), "GSM",
                            cellStrengthG.getDbm(), NetworkType.typeForCode("G"), location);
                }
                case "CellInfoLte": {
                    GsmOperator g = new GsmOperator(((CellInfoLte) cellInfo).getCellIdentity());
                    CellSignalStrengthLte cellStrengthL = ((CellInfoLte) cellInfo).getCellSignalStrength();
                    return addOrUpdateCell(g.getOperatorKeyString(), g.getOperatorString(), g.getXfcn(), "LTE",
                            cellStrengthL.getDbm(), NetworkType.typeForCode("L"), location);
                }
                case "CellInfoWcdma": {
                    GsmOperator g = new GsmOperator(((CellInfoWcdma) cellInfo).getCellIdentity());
                    CellSignalStrengthWcdma cellStrengthW = ((CellInfoWcdma) cellInfo).getCellSignalStrength();
                    return addOrUpdateCell(g.getOperatorKeyString(), g.getOperatorString(), g.getXfcn(), "WCDMA",
                            cellStrengthW.getDbm(), NetworkType.typeForCode("D"), location);
                }
                case "CellInfoNr":
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        GsmOperator g = new GsmOperator((CellIdentityNr) ((CellInfoNr) cellInfo).getCellIdentity());
                        CellSignalStrength cellStrength = ((CellInfoNr) cellInfo).getCellSignalStrength();
                        return addOrUpdateCell(g.getOperatorKeyString(), g.getOperatorString(), g.getXfcn(), "NR",
                                cellStrength.getDbm(), NetworkType.typeForCode("N"), location);
                    }
                    break;
                default:
                    Logging.warn("Unknown cell case: " + cellInfo.getClass().getSimpleName());
                    break;
            }
        } catch (GsmOperatorException e) {
            // skip invalid cell data
        }
        return null;
    }

    private Network handleSingleCellLocation(final CellLocation cellLocation,
                                             final String networkOperator,
                                             final String networkOperatorName,
                                             final int networkTypeId,
                                             final String networkCountryIso,
                                             final Location location) {
        String bssid = null;
        NetworkType type = null;
        String ssid = null;
        Network network;

        if (cellLocation == null) {
            return null;
        }
        if (cellLocation.getClass().getSimpleName().equals("CdmaCellLocation")) {
            try {
                CdmaCellLocation cdma = (CdmaCellLocation) cellLocation;
                final int systemId = cdma.getSystemId();
                final int networkId = cdma.getNetworkId();
                final int baseStationId = cdma.getBaseStationId();
                if (systemId > 0 && networkId >= 0 && baseStationId >= 0) {
                    bssid = systemId + "_" + networkId + "_" + baseStationId;
                    type = NetworkType.CDMA;
                }
                ssid = networkOperatorName;
            } catch (Exception ex) {
                Logging.error("CDMA reflection exception: " + ex);
            }
        } else if (cellLocation instanceof GsmCellLocation) {
            GsmCellLocation gsmCellLocation = (GsmCellLocation) cellLocation;
            if (gsmCellLocation.getLac() >= 0 && gsmCellLocation.getCid() >= 0) {
                bssid = networkOperator + "_" + gsmCellLocation.getLac() + "_" + gsmCellLocation.getCid();
                try {
                    ssid = GsmOperator.getOperatorName(networkOperator);
                } catch (android.database.SQLException sex) {
                    Logging.error("failed to get op for " + networkOperator);
                }
                type = NetworkType.GSM;
            }
            if (networkOperator == null || networkOperator.isEmpty()) {
                return null;
            }
        } else {
            Logging.warn("Unhandled CellLocation type: " + cellLocation.getClass().getSimpleName());
            return null;
        }

        if (bssid == null) {
            return null;
        }

        final String networkType = CellNetworkLegend.getNetworkTypeName(networkTypeId);
        final String capabilities = networkType + ";" + networkCountryIso;
        int strength = 0;
        PhoneState phoneState = mainActivity.getPhoneState();
        if (phoneState != null) {
            strength = phoneState.getStrength();
        }
        if (NetworkType.GSM.equals(type)) {
            strength = gsmDBmMagicDecoderRing(strength);
        }

        final ConcurrentLinkedHashMap<String, Network> networkCache = MainActivity.getNetworkCache();
        final boolean newForRun = runCells.add(bssid);
        network = networkCache.get(bssid);
        if (network == null) {
            network = new Network(bssid, ssid, 0, capabilities, strength, type);
            networkCache.put(network.getBssid(), network);
        } else {
            network.setLevel(strength);
        }
        MainActivity.recordRssiSample(network.getBssid(), network.getLevel());
        if (location != null && (newForRun || network.getLatLng() == null)) {
            network.setLatLng(new LatLng(location.getLatitude(), location.getLongitude()));
        }
        if (location != null) {
            dbHelper.addObservation(network, location, newForRun);
        }
        return network;
    }

    @SuppressWarnings("SameParameterValue")
    private int gsmDBmMagicDecoderRing(int strength) {
        if (strength == 99) {
            return CELL_MIN_STRENGTH;
        }
        return strength * 2 + CELL_MIN_STRENGTH;
    }

    private Network handleSingleCdmaInfo(final CellInfoCdma cellInfo, final String networkOperator, final Location location) {
        CellIdentityCdma cellIdentC = cellInfo.getCellIdentity();
        CellSignalStrengthCdma cellStrengthC = cellInfo.getCellSignalStrength();
        final int bssIdInt = cellIdentC.getBasestationId();
        final int netIdInt = cellIdentC.getNetworkId();
        final int systemIdInt = cellIdentC.getSystemId();
        if (bssIdInt == Integer.MAX_VALUE || netIdInt == Integer.MAX_VALUE || systemIdInt == Integer.MAX_VALUE) {
            Logging.info("Discarding CDMA cell with invalid ID");
            return null;
        }
        final String networkKey = systemIdInt + "_" + netIdInt + "_" + bssIdInt;
        final int dBmLevel = cellStrengthC.getDbm();
        return addOrUpdateCell(networkKey, networkOperator, 0, "CDMA", dBmLevel, NetworkType.typeForCode("C"), location);
    }

    private Network addOrUpdateCell(final String bssid, final String operator,
                                    final int frequency, final String networkTypeName,
                                    final int strength, final NetworkType type,
                                    final Location location) {
        final String capabilities = networkTypeName + ";" + operator;
        final ConcurrentLinkedHashMap<String, Network> networkCache = MainActivity.getNetworkCache();
        final boolean newForRun = runCells.add(bssid);

        Network network = networkCache.get(bssid);
        try {
            final String operatorName = GsmOperator.getOperatorName(operator);
            if (network == null) {
                network = new Network(bssid, operatorName, frequency, capabilities,
                        (strength == Integer.MAX_VALUE) ? CELL_MIN_STRENGTH : strength, type);
                networkCache.put(network.getBssid(), network);
            } else {
                network.setLevel((strength == Integer.MAX_VALUE) ? CELL_MIN_STRENGTH : strength);
                network.setFrequency(frequency);
            }
            MainActivity.recordRssiSample(network.getBssid(), network.getLevel());
            if (location != null && (newForRun || network.getLatLng() == null)) {
                network.setLatLng(new LatLng(location.getLatitude(), location.getLongitude()));
            }
            if (location != null) {
                dbHelper.addObservation(network, location, newForRun);
            }
        } catch (android.database.SQLException sex) {
            Logging.error("Error in add/update cell:", sex);
        }
        return network;
    }
}
