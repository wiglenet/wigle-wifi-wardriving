package net.wigle.wigleandroid.model;

import android.net.MacAddress;
import android.net.wifi.MloLink;
import android.net.wifi.ScanResult;
import android.os.Build;

import androidx.annotation.RequiresApi;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

/**
 * Everything Android's public API reports about a WiFi network in one scan, beyond what's kept in
 * {@link Network}. A null field means this version of Android doesn't report it, or had no value.
 */
public final class WifiScanDetail {
    private static final int WPS_OUI_AND_TYPE = 0x0050f204;

    public final String ssid;
    public final String capabilities;
    public final int frequency;
    /** microseconds since boot when the network was last seen */
    public final long timestamp;
    /** one of the ScanResult.CHANNEL_WIDTH constants, not MHz */
    public final int channelWidth;
    public final int centerFreq0;
    public final int centerFreq1;
    public final String operatorFriendlyName;
    public final String venueName;
    public final boolean passpoint;
    public final boolean rtt80211mc;

    // API 30
    /** one of the ScanResult.WIFI_STANDARD constants */
    public final Integer wifiStandard;
    /** never null, but empty before API 30 */
    public final BeaconElements elements;

    // API 33
    public final String apMldMac;
    public final Integer apMloLinkId;
    /** JSON array of link_id, band, channel, ap_mac */
    public final String affiliatedMloLinks;
    /** comma-separated WifiInfo.SECURITY_TYPE constants */
    public final String securityTypes;

    // API 35
    public final Boolean rtt80211azNtb;
    public final Boolean twtResponder;

    // API 36
    public final Boolean secureHeLtf;
    public final Boolean rangingFrameProtection;

    @SuppressWarnings("deprecation") // operatorFriendlyName, venueName: still filled in on older devices
    public WifiScanDetail(final ScanResult result) {
        ssid = result.SSID;
        capabilities = result.capabilities;
        frequency = result.frequency;
        timestamp = result.timestamp;
        channelWidth = result.channelWidth;
        centerFreq0 = result.centerFreq0;
        centerFreq1 = result.centerFreq1;
        operatorFriendlyName = textOrNull(result.operatorFriendlyName);
        venueName = textOrNull(result.venueName);
        passpoint = result.isPasspointNetwork();
        rtt80211mc = result.is80211mcResponder();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            wifiStandard = result.getWifiStandard();
            elements = readElements(result.getInformationElements());
        } else {
            wifiStandard = null;
            elements = BeaconElements.none();
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            final MacAddress mldMac = result.getApMldMacAddress();
            apMldMac = mldMac == null ? null : mldMac.toString();
            final int linkId = result.getApMloLinkId();
            apMloLinkId = linkId == MloLink.INVALID_MLO_LINK_ID ? null : linkId;
            affiliatedMloLinks = encodeMloLinks(result.getAffiliatedMloLinks());
            securityTypes = joinInts(result.getSecurityTypes());
        } else {
            apMldMac = null;
            apMloLinkId = null;
            affiliatedMloLinks = null;
            securityTypes = null;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            rtt80211azNtb = result.is80211azNtbResponder();
            twtResponder = result.isTwtResponder();
        } else {
            rtt80211azNtb = null;
            twtResponder = null;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            secureHeLtf = result.isSecureHeLtfSupported();
            rangingFrameProtection = result.isRangingFrameProtectionRequired();
        } else {
            secureHeLtf = null;
            rangingFrameProtection = null;
        }
    }

    /**
     * Read only the WPS manufacturer: quick enough for every network in every scan
     * @return the manufacturer, or null if there isn't one
     */
    @RequiresApi(Build.VERSION_CODES.R)
    public static String readManufacturer(final List<ScanResult.InformationElement> reported) {
        final List<ScanResult.InformationElement> wps = new ArrayList<>();
        for (final ScanResult.InformationElement element : reported) {
            if (element.getId() == BeaconElements.EID_VENDOR) {
                final ByteBuffer data = element.getBytes();
                if (data.remaining() >= 4 && data.getInt(0) == WPS_OUI_AND_TYPE) {
                    wps.add(element);
                }
            }
        }
        return wps.isEmpty() ? null : readElements(wps).apInfo.manufacturer;
    }

    @RequiresApi(Build.VERSION_CODES.R)
    static BeaconElements readElements(final List<ScanResult.InformationElement> reported) {
        if (reported == null) {
            return BeaconElements.none();
        }
        final List<BeaconElements.Element> elements = new ArrayList<>(reported.size());
        for (final ScanResult.InformationElement element : reported) {
            if (element != null) {
                final ByteBuffer data = element.getBytes();
                final byte[] payload = new byte[data.remaining()];
                data.get(payload);
                elements.add(new BeaconElements.Element(element.getId(), element.getIdExt(), payload));
            }
        }
        return new BeaconElements(elements);
    }

    /**
     * Identifies this version of the network's beacon: the same for as long as nothing but
     * {@link #timestamp} and {@link BeaconElements#changing} changes. WPS is left out, since access points
     * only sometimes send it in full.
     */
    public long beaconHash() {
        final Object[] fields = {ssid, capabilities, frequency, channelWidth, centerFreq0, centerFreq1,
                operatorFriendlyName, venueName, passpoint, rtt80211mc, wifiStandard, apMldMac, apMloLinkId,
                affiliatedMloLinks, securityTypes, rtt80211azNtb, twtResponder, secureHeLtf,
                rangingFrameProtection};
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-1");
        } catch (final NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex); // required of every Android device
        }
        for (final Object field : fields) {
            digest.update((field == null ? "\1" : field.toString()).getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
        }
        for (final byte[] element : elements.steady) {
            digest.update(element);
        }
        return ByteBuffer.wrap(digest.digest()).getLong();
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    static String encodeMloLinks(final List<MloLink> links) {
        if (links == null || links.isEmpty()) {
            return null;
        }
        final JsonArray array = new JsonArray();
        for (final MloLink link : links) {
            final JsonObject json = new JsonObject();
            json.addProperty("link_id", link.getLinkId());
            json.addProperty("band", link.getBand());
            json.addProperty("channel", link.getChannel());
            final MacAddress mac = link.getApMacAddress();
            if (mac != null) {
                json.addProperty("ap_mac", mac.toString());
            }
            array.add(json);
        }
        return array.toString();
    }

    private static String joinInts(final int[] values) {
        if (values == null || values.length == 0) {
            return null;
        }
        final StringBuilder builder = new StringBuilder();
        for (final int value : values) {
            if (builder.length() > 0) {
                builder.append(',');
            }
            builder.append(value);
        }
        return builder.toString();
    }

    private static String textOrNull(final CharSequence text) {
        return text == null || text.length() == 0 ? null : text.toString();
    }
}
