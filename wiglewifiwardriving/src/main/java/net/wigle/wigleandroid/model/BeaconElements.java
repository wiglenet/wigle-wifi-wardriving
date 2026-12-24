package net.wigle.wigleandroid.model;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The information elements of a beacon or probe response: the raw elements worth keeping, and what we read
 * from them. Removing serial numbers is best effort: WPS elements and HP's vendor element are dropped once
 * read, and a serial number that WPS reveals is blanked wherever else it appears in the same beacon, but
 * other vendors' elements could have one we don't recognize.
 */
public final class BeaconElements {
    private static final int EID_TIM = 5;
    private static final int EID_COUNTRY = 7;
    private static final int EID_BSS_LOAD = 11;
    private static final int EID_TPC_REPORT = 35;
    private static final int EID_HT_CAPABILITIES = 45;
    private static final int EID_RSN = 48;
    private static final int EID_MESH_ID = 114;
    private static final int EID_VHT_CAPABILITIES = 191;
    private static final int EID_REDUCED_NEIGHBOR_REPORT = 201;
    private static final int EID_VENDOR = 221;
    private static final int EID_FRAGMENT = 242;
    private static final int EID_EXTENSION = 255;
    private static final int EXT_HE_CAPABILITIES = 35;
    private static final int MAX_ELEMENT_LENGTH = 255;
    private static final String HEX_DIGITS = "0123456789abcdef";

    /** traffic map, load, channel switch and quiet countdowns, time, message integrity, Cisco client count */
    private static final Set<Integer> CHANGING_EIDS = new HashSet<>(Arrays.asList(EID_TIM, EID_BSS_LOAD,
            37, 40, 60, 69, 76, 133));
    /** Quantenna status */
    private static final byte[] CHANGING_VENDOR_PREFIX = {0x00, 0x26, (byte) 0x86, 0x17};

    private static final byte[] WPS_PREFIX = {0x00, 0x50, (byte) 0xf2, 0x04};
    /** carries the serial number, on printers */
    private static final byte[] HP_PREFIX = {0x08, 0x00, 0x09};

    private static final int WPS_DEVICE_NAME = 0x1011;
    private static final int WPS_MANUFACTURER = 0x1021;
    private static final int WPS_MODEL_NAME = 0x1023;
    private static final int WPS_MODEL_NUMBER = 0x1024;
    private static final int WPS_SERIAL_NUMBER = 0x1042;
    private static final int WPS_UUID = 0x1047;
    /** shorter "serial numbers" are placeholders, and would blank unrelated data */
    private static final int MIN_SERIAL_LENGTH = 6;

    public static final int PMF_OFF = 0;
    public static final int PMF_CAPABLE = 1;
    public static final int PMF_REQUIRED = 2;

    /** an element as reported: for extended elements, id is 255 and the payload doesn't include idExt */
    public static final class Element {
        final int id;
        final int idExt;
        final byte[] payload;

        public Element(final int id, final int idExt, final byte[] payload) {
            this.id = id;
            this.idExt = idExt;
            this.payload = payload;
        }

        private boolean isVendor(final byte[] prefix) {
            return id == EID_VENDOR && startsWith(payload, prefix);
        }

        /**
         * The element as it appears over the air: one octet of id, one of length, then the payload, which
         * for extended elements starts with the extended id. As in the standard, a payload that doesn't fit
         * is continued in fragment (242) elements.
         */
        byte[] toBytes() {
            final ByteArrayOutputStream out = new ByteArrayOutputStream(payload.length + 3);
            final int header = id == EID_EXTENSION ? 1 : 0;
            int offset = Math.min(payload.length, MAX_ELEMENT_LENGTH - header);
            out.write(id);
            out.write(offset + header);
            if (header == 1) {
                out.write(idExt);
            }
            out.write(payload, 0, offset);
            while (offset < payload.length) {
                final int chunk = Math.min(payload.length - offset, MAX_ELEMENT_LENGTH);
                out.write(EID_FRAGMENT);
                out.write(chunk);
                out.write(payload, offset, chunk);
                offset += chunk;
            }
            return out.toByteArray();
        }
    }

    /** another access point that this one says is nearby. We haven't observed it. */
    public static final class Neighbor {
        public final String bssid;
        public final int operatingClass;
        public final int channel;

        Neighbor(final String bssid, final int operatingClass, final int channel) {
            this.bssid = bssid;
            this.operatingClass = operatingClass;
            this.channel = channel;
        }
    }

    /** what the access point says it is, by way of WPS. Any field can be null; access points often send only some. */
    public static final class ApInfo {
        public String manufacturer;
        public String modelName;
        public String modelNumber;
        public String deviceName;
        public String uuid;

        public boolean isEmpty() {
            return manufacturer == null && modelName == null && modelNumber == null && deviceName == null
                    && uuid == null;
        }
    }

    /** raw elements that rarely change for an access point, in order */
    public final List<byte[]> steady = new ArrayList<>();
    /** raw elements that can change with every beacon, or null if none */
    public final byte[] changing;
    public final ApInfo apInfo = new ApInfo();
    public final List<Neighbor> neighbors = new ArrayList<>();
    public String country;
    /** in dBm, as claimed by the access point */
    public Integer txPower;
    public Integer spatialStreams;
    /** protected management frames: one of the PMF constants, or null if the network doesn't use RSN */
    public Integer pmf;
    public String meshId;

    public BeaconElements(final List<Element> elements) {
        final String serial = readWps(elements);
        final byte[] serialBytes = serial == null ? null : serial.getBytes(StandardCharsets.ISO_8859_1);
        final ByteArrayOutputStream changingOut = new ByteArrayOutputStream();
        for (final Element original : elements) {
            if (original.isVendor(WPS_PREFIX) || original.isVendor(HP_PREFIX)) {
                continue;
            }
            // ALIBI: the network name is recorded everywhere else regardless, so leave it be
            final Element element = original.id == 0 ? original
                    : new Element(original.id, original.idExt, blank(original.payload, serialBytes));
            final byte[] bytes = element.toBytes();
            if (CHANGING_EIDS.contains(element.id) || element.isVendor(CHANGING_VENDOR_PREFIX)) {
                changingOut.write(bytes, 0, bytes.length);
            } else {
                steady.add(bytes);
            }
            read(element);
        }
        changing = changingOut.size() == 0 ? null : changingOut.toByteArray();
    }

    private void read(final Element element) {
        final byte[] data = element.payload;
        switch (element.id) {
            case EID_COUNTRY:
                if (data.length >= 2 && isAlphanumeric(data[0]) && isAlphanumeric(data[1])) {
                    country = new String(data, 0, 2, StandardCharsets.US_ASCII);
                }
                break;
            case EID_TPC_REPORT:
                if (data.length >= 1) {
                    txPower = (int) data[0];
                }
                break;
            case EID_HT_CAPABILITIES:
                if (data.length >= 7) {
                    int streams = 0;
                    for (int i = 3; i < 7; i++) {
                        if (data[i] != 0) {
                            streams++;
                        }
                    }
                    addStreams(streams);
                }
                break;
            case EID_VHT_CAPABILITIES:
                addStreamsFromMcsMap(data, 4);
                break;
            case EID_EXTENSION:
                if (element.idExt == EXT_HE_CAPABILITIES) {
                    addStreamsFromMcsMap(data, 17);
                }
                break;
            case EID_RSN:
                readRsn(data);
                break;
            case EID_MESH_ID:
                if (data.length > 0) {
                    meshId = new String(data, StandardCharsets.UTF_8);
                }
                break;
            case EID_REDUCED_NEIGHBOR_REPORT:
                readNeighbors(data);
                break;
            default:
                break;
        }
    }

    private void addStreams(final int streams) {
        if (streams > 0 && (spatialStreams == null || streams > spatialStreams)) {
            spatialStreams = streams;
        }
    }

    /** two bits for each of eight streams, where 3 means unsupported */
    private void addStreamsFromMcsMap(final byte[] data, final int offset) {
        if (data.length < offset + 2) {
            return;
        }
        final int map = littleEndian16(data, offset);
        int streams = 0;
        for (int i = 0; i < 8; i++) {
            if (((map >> (2 * i)) & 3) != 3) {
                streams++;
            }
        }
        addStreams(streams);
    }

    /** version (2), group cipher (4), then counted lists of 4-octet ciphers and key managements, capabilities (2) */
    private void readRsn(final byte[] data) {
        pmf = PMF_OFF;
        int offset = 6;
        for (int list = 0; list < 2; list++) {
            if (data.length < offset + 2) {
                return;
            }
            offset += 2 + 4 * littleEndian16(data, offset);
        }
        if (data.length < offset + 2) {
            return;
        }
        final int capabilities = littleEndian16(data, offset);
        if ((capabilities & 0x40) != 0) {
            pmf = PMF_REQUIRED;
        } else if ((capabilities & 0x80) != 0) {
            pmf = PMF_CAPABLE;
        }
    }

    /**
     * Sets of: header (2), operating class (1), channel (1), then entries. The header has the type (bits 0-1),
     * the entry count less one (bits 4-7) and the entry length (bits 8-15). Entries of 7 or more octets
     * have the BSSID after one octet of timing.
     */
    private void readNeighbors(final byte[] data) {
        int offset = 0;
        while (offset + 4 <= data.length) {
            final int header = littleEndian16(data, offset);
            final int count = ((header >> 4) & 0x0f) + 1;
            final int length = header >> 8;
            final int operatingClass = data[offset + 2] & 0xff;
            final int channel = data[offset + 3] & 0xff;
            offset += 4;
            for (int i = 0; i < count && offset + length <= data.length; i++, offset += length) {
                if ((header & 3) == 0 && length >= 7) {
                    final String bssid = macAt(data, offset + 1);
                    if (!"00:00:00:00:00:00".equals(bssid) && !"ff:ff:ff:ff:ff:ff".equals(bssid)) {
                        neighbors.add(new Neighbor(bssid, operatingClass, channel));
                    }
                }
            }
        }
    }

    /**
     * @return the serial number, or null if there isn't a meaningful one
     */
    private String readWps(final List<Element> elements) {
        // attributes can continue across elements
        final ByteArrayOutputStream joined = new ByteArrayOutputStream();
        for (final Element element : elements) {
            if (element.isVendor(WPS_PREFIX)) {
                joined.write(element.payload, WPS_PREFIX.length, element.payload.length - WPS_PREFIX.length);
            }
        }
        final byte[] data = joined.toByteArray();
        String serial = null;
        boolean hasSerial = false;
        byte[] uuid = null;
        int offset = 0;
        while (offset + 4 <= data.length) {
            final int type = bigEndian16(data, offset);
            final int length = bigEndian16(data, offset + 2);
            offset += 4;
            if (offset + length > data.length) {
                break;
            }
            final byte[] value = Arrays.copyOfRange(data, offset, offset + length);
            offset += length;
            switch (type) {
                case WPS_DEVICE_NAME:
                    apInfo.deviceName = text(value, StandardCharsets.UTF_8);
                    break;
                case WPS_MANUFACTURER:
                    apInfo.manufacturer = text(value, StandardCharsets.UTF_8);
                    break;
                case WPS_MODEL_NAME:
                    apInfo.modelName = text(value, StandardCharsets.UTF_8);
                    break;
                case WPS_MODEL_NUMBER:
                    apInfo.modelNumber = text(value, StandardCharsets.UTF_8);
                    break;
                case WPS_SERIAL_NUMBER:
                    hasSerial = true;
                    // ALIBI: a one-to-one charset, so it can be turned back into the bytes to look for
                    serial = text(value, StandardCharsets.ISO_8859_1);
                    break;
                case WPS_UUID:
                    if (value.length == 16 && !isZero(value)) {
                        uuid = value;
                        apInfo.uuid = toHex(value, 0, value.length, false);
                    }
                    break;
                default:
                    break;
            }
        }
        if (!hasSerial) {
            // ALIBI: these can contain the serial number, and without it we can't tell
            apInfo.deviceName = null;
            apInfo.uuid = null;
        }
        if (!isMeaningfulSerial(serial)) {
            return null;
        }
        apInfo.deviceName = without(apInfo.deviceName, serial);
        apInfo.manufacturer = without(apInfo.manufacturer, serial);
        apInfo.modelName = without(apInfo.modelName, serial);
        apInfo.modelNumber = without(apInfo.modelNumber, serial);
        // some build the UUID from the serial number, as text or as hex digits
        if (uuid != null && (apInfo.uuid.contains(serial.toLowerCase(Locale.US))
                || blank(uuid, serial.getBytes(StandardCharsets.ISO_8859_1)) != uuid)) {
            apInfo.uuid = null;
        }
        return serial;
    }

    private boolean isMeaningfulSerial(final String serial) {
        if (serial == null || serial.length() < MIN_SERIAL_LENGTH) {
            return false;
        }
        // some put the model in the serial number field
        if (serial.equals(apInfo.modelName) || serial.equals(apInfo.modelNumber) || serial.equals(apInfo.manufacturer)) {
            return false;
        }
        final Set<Character> distinct = new HashSet<>();
        for (final char c : serial.toCharArray()) {
            distinct.add(c);
        }
        return distinct.size() > 2;
    }

    private static String without(final String text, final String serial) {
        if (text == null) {
            return null;
        }
        final String result = Pattern.compile(Pattern.quote(serial), Pattern.CASE_INSENSITIVE).matcher(text)
                .replaceAll("").trim();
        return result.isEmpty() ? null : result;
    }

    private static byte[] blank(final byte[] data, final byte[] serial) {
        if (serial == null) {
            return data;
        }
        byte[] result = data;
        for (int i = 0; i + serial.length <= data.length; i++) {
            if (matchesIgnoringCase(data, i, serial)) {
                if (result == data) {
                    result = data.clone();
                }
                Arrays.fill(result, i, i + serial.length, (byte) 0);
            }
        }
        return result;
    }

    private static boolean startsWith(final byte[] data, final byte[] prefix) {
        return data.length >= prefix.length && Arrays.equals(Arrays.copyOf(data, prefix.length), prefix);
    }

    private static int lowerCase(final byte b) {
        return b >= 'A' && b <= 'Z' ? b + ('a' - 'A') : b;
    }

    private static boolean matchesIgnoringCase(final byte[] data, final int offset, final byte[] expected) {
        for (int i = 0; i < expected.length; i++) {
            if (lowerCase(data[offset + i]) != lowerCase(expected[i])) {
                return false;
            }
        }
        return true;
    }

    private static String text(final byte[] value, final Charset charset) {
        final String result = new String(value, charset).replace("\0", "").trim();
        return result.isEmpty() ? null : result;
    }

    private static boolean isZero(final byte[] value) {
        for (final byte b : value) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    private static boolean isAlphanumeric(final byte b) {
        return (b >= 'A' && b <= 'Z') || (b >= 'a' && b <= 'z') || (b >= '0' && b <= '9');
    }

    private static String macAt(final byte[] data, final int offset) {
        return toHex(data, offset, 6, true);
    }

    /** ALIBI: String.format is far too slow to run on every observation */
    private static String toHex(final byte[] data, final int offset, final int length, final boolean colons) {
        final StringBuilder builder = new StringBuilder(length * 3);
        for (int i = offset; i < offset + length; i++) {
            if (colons && i > offset) {
                builder.append(':');
            }
            builder.append(HEX_DIGITS.charAt((data[i] >> 4) & 0x0f)).append(HEX_DIGITS.charAt(data[i] & 0x0f));
        }
        return builder.toString();
    }

    private static int littleEndian16(final byte[] data, final int offset) {
        return (data[offset] & 0xff) | ((data[offset + 1] & 0xff) << 8);
    }

    private static int bigEndian16(final byte[] data, final int offset) {
        return ((data[offset] & 0xff) << 8) | (data[offset + 1] & 0xff);
    }

    static BeaconElements none() {
        return new BeaconElements(Collections.emptyList());
    }
}
