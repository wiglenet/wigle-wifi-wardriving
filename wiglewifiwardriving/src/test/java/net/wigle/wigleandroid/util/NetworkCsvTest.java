package net.wigle.wigleandroid.util;

import net.wigle.wigleandroid.background.ObservationUploader;
import net.wigle.wigleandroid.model.Network;
import net.wigle.wigleandroid.model.NetworkType;

import org.junit.Assert;
import org.junit.Test;

/**
 * Parsing of the WigleWifi-1.4 CSV the server vends for per-transaction downloads.
 */
public class NetworkCsvTest {

    @Test
    public void acceptsOnly14ColumnHeader() {
        Assert.assertTrue(NetworkCsv.isSupportedColumnHeader(NetworkCsv.CSV_1_4_COLUMN_HEADERS));
        Assert.assertTrue(NetworkCsv.isSupportedColumnHeader(NetworkCsv.CSV_1_4_COLUMN_HEADERS + "\r"));
        // the app's own upload format has more columns, so the 1.4 parser can't read it
        Assert.assertFalse(NetworkCsv.isSupportedColumnHeader(ObservationUploader.CSV_COLUMN_HEADERS));
        Assert.assertFalse(NetworkCsv.isSupportedColumnHeader("WigleWifi-1.4,appRelease=2.111,model=x"));
        Assert.assertFalse(NetworkCsv.isSupportedColumnHeader(null));
    }

    @Test
    public void parsesWiFiRow() {
        final Network n = NetworkCsv.fromWiGLEWirelessCsvLine(
                "AA:BB:CC:DD:EE:FF,My Net,[WPA2-PSK-CCMP][ESS],2026-12-01 18:30:00,6,-67,37.1,-122.2,12.5,4.0,WIFI");
        Assert.assertEquals(NetworkType.WIFI, n.getType());
        Assert.assertEquals("aa:bb:cc:dd:ee:ff", n.getBssid());
        Assert.assertEquals("My Net", n.getSsid());
        Assert.assertEquals("[WPA2-PSK-CCMP][ESS]", n.getCapabilities());
        Assert.assertEquals(2437, n.getFrequency());
        Assert.assertEquals(Integer.valueOf(6), n.getChannel());
        Assert.assertEquals(-67, n.getLevel());
    }

    @Test
    public void parsesQuotedSsidWithComma() {
        final Network n = NetworkCsv.fromWiGLEWirelessCsvLine(
                "AA:BB:CC:DD:EE:FF,\"Cafe, Free\",[ESS],2026-12-01 18:30:00,36,-70,37.1,-122.2,0,5,WIFI");
        Assert.assertEquals("Cafe, Free", n.getSsid());
        Assert.assertEquals(5180, n.getFrequency());
        Assert.assertEquals(Integer.valueOf(36), n.getChannel());
    }

    @Test
    public void parsesBluetoothRowsWithBlankChannel() {
        final Network bt = NetworkCsv.fromWiGLEWirelessCsvLine(
                "11:22:33:44:55:66,Headset,Headphones;10,2026-12-01 18:30:00,,-80,37.1,-122.2,0,5,BT");
        Assert.assertEquals(NetworkType.BT, bt.getType());
        Assert.assertEquals(0, bt.getFrequency());
        Assert.assertNull(bt.getChannel());
        Assert.assertEquals(-80, bt.getLevel());

        final Network ble = NetworkCsv.fromWiGLEWirelessCsvLine(
                "4a:ea:62:c2:78:19,,Misc,2026-12-01 18:30:00,0,-90,37.1,-122.2,0,5,BLE");
        Assert.assertEquals(NetworkType.BLE, ble.getType());
        Assert.assertEquals(0, ble.getFrequency());
        Assert.assertNull(ble.getChannel());
    }

    @Test
    public void unknownWiFiChannelGivesNoChannel() {
        final Network n = NetworkCsv.fromWiGLEWirelessCsvLine(
                "AA:BB:CC:DD:EE:FF,x,[ESS],2026-12-01 18:30:00,0,-67,37.1,-122.2,0,5,WIFI");
        Assert.assertEquals(0, n.getFrequency());
        Assert.assertNull(n.getChannel());
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsShortRow() {
        NetworkCsv.fromWiGLEWirelessCsvLine("AA:BB:CC:DD:EE:FF,x,[ESS],2026-12-01 18:30:00,6,-67");
    }

    @Test
    public void csvTimesAreUtc() {
        // 2026-12-01 18:30:00 UTC
        Assert.assertEquals(1796149800000L, CsvUtil.getUnixtimeForString("2026-12-01 18:30:00"));
    }
}
