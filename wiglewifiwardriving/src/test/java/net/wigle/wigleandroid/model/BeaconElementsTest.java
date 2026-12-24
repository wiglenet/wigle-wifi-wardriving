package net.wigle.wigleandroid.model;

import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;

public class BeaconElementsTest {
    private static final String SERIAL = "CN1A2B3C4D";

    private static byte[] bytes(final int... values) {
        final byte[] result = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            result[i] = (byte) values[i];
        }
        return result;
    }

    private static byte[] join(final byte[]... parts) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (final byte[] part : parts) {
            out.write(part, 0, part.length);
        }
        return out.toByteArray();
    }

    private static byte[] ascii(final String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] wpsText(final int type, final String text) {
        return join(bytes(type >> 8, type, 0, text.length()), ascii(text));
    }

    private static BeaconElements.Element element(final int id, final byte[] payload) {
        return new BeaconElements.Element(id, 0, payload);
    }

    private static BeaconElements.Element wps(final byte[]... attributes) {
        return element(221, join(bytes(0x00, 0x50, 0xf2, 0x04), join(attributes)));
    }

    private static BeaconElements read(final BeaconElements.Element... elements) {
        return new BeaconElements(Arrays.asList(elements));
    }

    @Test
    public void separatesSteadyFromChanging() {
        final BeaconElements read = read(element(0, ascii("hi")), element(5, bytes(0, 1, 0, 0)),
                new BeaconElements.Element(255, 36, bytes(1, 0xfe)), element(11, bytes(2, 0, 50, 0, 0)));
        Assert.assertEquals(2, read.steady.size());
        Assert.assertArrayEquals(bytes(0, 2, 'h', 'i'), read.steady.get(0));
        Assert.assertArrayEquals(bytes(255, 3, 36, 1, 0xfe), read.steady.get(1));
        Assert.assertArrayEquals(bytes(5, 4, 0, 1, 0, 0, 11, 5, 2, 0, 50, 0, 0), read.changing);
        Assert.assertNull(read(element(0, ascii("hi"))).changing);
    }

    @Test
    public void countersAreChanging() {
        final BeaconElements read = read(element(76, bytes(1)), element(133, bytes(2)),
                element(221, bytes(0, 0x26, 0x86, 0x17, 9)), element(221, bytes(0, 0x26, 0x86, 0x01, 9)));
        Assert.assertEquals(1, read.steady.size());
        Assert.assertArrayEquals(bytes(76, 1, 1, 133, 1, 2, 221, 5, 0, 0x26, 0x86, 0x17, 9), read.changing);
    }

    @Test
    public void ignoresIdentifiersWithoutASerialNumberToCheck() {
        final byte[] uuid = join(bytes(0x10, 0x47, 0, 16), new byte[15], bytes(1));
        final BeaconElements read = read(wps(uuid, wpsText(0x1011, "Printer " + SERIAL), wpsText(0x1023, "LaserJet")));
        Assert.assertNull(read.apInfo.uuid);
        Assert.assertNull(read.apInfo.deviceName);
        Assert.assertEquals("LaserJet", read.apInfo.modelName);
        Assert.assertNotNull(read(wps(uuid, wpsText(0x1042, "none"))).apInfo.uuid);
    }

    @Test
    public void serialNumberCaseDoesNotMatter() {
        final BeaconElements read = read(wps(wpsText(0x1042, SERIAL), wpsText(0x1011, "Printer cn1a2b3c4d")),
                element(221, join(bytes(0xaa, 0xbb, 0xcc), ascii("cn1a2b3c4d"))));
        Assert.assertEquals("Printer", read.apInfo.deviceName);
        Assert.assertArrayEquals(join(bytes(221, 13, 0xaa, 0xbb, 0xcc), new byte[10]), read.steady.get(0));
    }

    @Test
    public void fragmentsOversizedElements() {
        final byte[] packed = read(new BeaconElements.Element(255, 107, new byte[300])).steady.get(0);
        // 254 payload octets after the extended id, then the other 46
        Assert.assertEquals(2 + 255 + 2 + 46, packed.length);
        Assert.assertEquals((byte) 242, packed[257]);
        Assert.assertEquals(46, packed[258]);
    }

    @Test
    public void readsWpsWithoutTheSerialNumber() {
        final BeaconElements read = read(
                wps(wpsText(0x1021, "HP"), wpsText(0x1023, "LaserJet"), wpsText(0x1042, SERIAL)),
                // continued in a second element
                wps(wpsText(0x1011, "HP LaserJet " + SERIAL)),
                element(221, join(bytes(0x08, 0x00, 0x09, 0x00), ascii(SERIAL))),
                element(221, join(bytes(0xaa, 0xbb, 0xcc), ascii(SERIAL), bytes(9))));
        Assert.assertEquals("HP", read.apInfo.manufacturer);
        Assert.assertEquals("LaserJet", read.apInfo.modelName);
        Assert.assertEquals("HP LaserJet", read.apInfo.deviceName);
        Assert.assertNull(read.apInfo.modelNumber);
        // the WPS and HP elements are gone, and the serial number is blanked from the other
        Assert.assertEquals(1, read.steady.size());
        Assert.assertArrayEquals(bytes(221, 14, 0xaa, 0xbb, 0xcc, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 9), read.steady.get(0));
    }

    @Test
    public void dropsUuidMadeFromTheSerialNumber() {
        final byte[] uuidHeader = bytes(0x10, 0x47, 0, 16);
        final byte[] asText = join(uuidHeader, bytes(1, 2, 3, 4, 5, 6), ascii(SERIAL));
        Assert.assertNull(read(wps(asText, wpsText(0x1042, SERIAL))).apInfo.uuid);
        final byte[] asHex = join(uuidHeader, new byte[10], bytes(0xaa, 0xbb, 0xcc, 0x11, 0x22, 0x33));
        Assert.assertNull(read(wps(asHex, wpsText(0x1042, "AABBCC112233"))).apInfo.uuid);
        Assert.assertEquals("00000000000000000000aabbcc112233", read(wps(asHex, wpsText(0x1042, SERIAL))).apInfo.uuid);
    }

    @Test
    public void placeholderSerialNumbersBlankNothing() {
        final byte[] vendor = join(bytes(0xaa, 0xbb, 0xcc), ascii("000000Router1"));
        for (final String serial : new String[]{"000000", "1234", "Router1"}) {
            final BeaconElements read = read(wps(wpsText(0x1023, "Router1"), wpsText(0x1042, serial)),
                    element(221, vendor));
            Assert.assertEquals("Router1", read.apInfo.modelName);
            Assert.assertArrayEquals(join(bytes(221, vendor.length), vendor), read.steady.get(0));
        }
    }

    @Test
    public void readsProtectedManagementFrames() {
        final byte[] start = bytes(1, 0, 0, 0x0f, 0xac, 4, 1, 0, 0, 0x0f, 0xac, 4, 1, 0, 0, 0x0f, 0xac, 2);
        Assert.assertEquals((Integer) BeaconElements.PMF_OFF, read(element(48, join(start, bytes(0, 0)))).pmf);
        Assert.assertEquals((Integer) BeaconElements.PMF_CAPABLE, read(element(48, join(start, bytes(0x80, 0)))).pmf);
        Assert.assertEquals((Integer) BeaconElements.PMF_REQUIRED, read(element(48, join(start, bytes(0xc0, 0)))).pmf);
        // everything after the version is optional
        Assert.assertEquals((Integer) BeaconElements.PMF_OFF, read(element(48, bytes(1, 0))).pmf);
        Assert.assertNull(read(element(0, ascii("open"))).pmf);
    }

    @Test
    public void readsNeighbors() {
        final BeaconElements read = read(element(201, bytes(
                // two entries of 7 octets, class 131 channel 37
                0x10, 7, 131, 37, 0, 2, 0, 0, 0, 0, 1, 0, 2, 0, 0, 0, 0, 2,
                // one entry with only a short SSID: no BSSID to record
                0x00, 5, 81, 6, 0, 1, 2, 3, 4,
                // claims more than there is
                0x00, 7, 81, 1, 0, 2)));
        Assert.assertEquals(2, read.neighbors.size());
        Assert.assertEquals("02:00:00:00:00:02", read.neighbors.get(1).bssid);
        Assert.assertEquals(131, read.neighbors.get(1).operatingClass);
        Assert.assertEquals(37, read.neighbors.get(1).channel);
    }

    @Test
    public void readsRadioDetails() {
        final byte[] ht = new byte[26];
        ht[3] = (byte) 0xff;
        ht[4] = (byte) 0xff;
        final byte[] he = new byte[21];
        Arrays.fill(he, 17, 19, (byte) 0xff);
        he[17] = (byte) 0xaa; // four streams
        final BeaconElements read = read(element(45, ht), new BeaconElements.Element(255, 35, he),
                element(7, ascii("US ")), element(35, bytes(0xfe, 0)), element(114, ascii("mesh")));
        Assert.assertEquals((Integer) 4, read.spatialStreams);
        Assert.assertEquals("US", read.country);
        Assert.assertEquals((Integer) (-2), read.txPower);
        Assert.assertEquals("mesh", read.meshId);
    }

    @Test
    public void toleratesEmptyElements() {
        for (int id = 0; id < 256; id++) {
            final BeaconElements read = read(element(id, new byte[0]));
            Assert.assertEquals(1, read.steady.size() + (read.changing == null ? 0 : 1));
        }
        Assert.assertTrue(new BeaconElements(Collections.emptyList()).steady.isEmpty());
    }
}
