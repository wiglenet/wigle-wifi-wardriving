package net.wigle.wigleandroid.model;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.net.wifi.MloLink;
import android.net.wifi.ScanResult;

import org.junit.Assert;
import org.junit.Test;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;

public class WifiScanDetailTest {

    @Test
    public void readsReportedElements() {
        final ScanResult.InformationElement ie = mock(ScanResult.InformationElement.class);
        when(ie.getId()).thenReturn(255);
        when(ie.getIdExt()).thenReturn(36);
        when(ie.getBytes()).thenReturn(ByteBuffer.wrap(new byte[]{1, 2}).asReadOnlyBuffer());
        final BeaconElements elements = WifiScanDetail.readElements(Arrays.asList(ie, null));
        Assert.assertEquals(1, elements.steady.size());
        Assert.assertArrayEquals(new byte[]{(byte) 255, 3, 36, 1, 2}, elements.steady.get(0));
        Assert.assertTrue(WifiScanDetail.readElements(null).steady.isEmpty());
    }

    @Test
    public void readsManufacturer() {
        final ScanResult.InformationElement other = mock(ScanResult.InformationElement.class);
        when(other.getId()).thenReturn(221);
        when(other.getBytes()).thenReturn(ByteBuffer.wrap(new byte[]{0, 0x50}).asReadOnlyBuffer());
        Assert.assertNull(WifiScanDetail.readManufacturer(Collections.singletonList(other)));
        final ScanResult.InformationElement wps = mock(ScanResult.InformationElement.class);
        when(wps.getId()).thenReturn(221);
        when(wps.getBytes()).thenAnswer(call -> ByteBuffer.wrap(
                new byte[]{0, 0x50, (byte) 0xf2, 4, 0x10, 0x21, 0, 2, 'H', 'P'}).asReadOnlyBuffer());
        Assert.assertEquals("HP", WifiScanDetail.readManufacturer(Arrays.asList(other, wps)));
    }

    @Test
    public void hashIgnoresTimestampOnly() {
        final ScanResult result = mock(ScanResult.class);
        result.SSID = "net";
        result.frequency = 2412;
        final long hash = new WifiScanDetail(result).beaconHash();
        result.timestamp = 5;
        Assert.assertEquals(hash, new WifiScanDetail(result).beaconHash());
        result.frequency = 2437;
        Assert.assertNotEquals(hash, new WifiScanDetail(result).beaconHash());
    }

    @Test
    public void encodesMloLinksAsJson() {
        final MloLink link = mock(MloLink.class);
        when(link.getLinkId()).thenReturn(1);
        when(link.getBand()).thenReturn(8);
        when(link.getChannel()).thenReturn(37);
        Assert.assertEquals("[{\"link_id\":1,\"band\":8,\"channel\":37}]",
                WifiScanDetail.encodeMloLinks(Collections.singletonList(link)));
        Assert.assertNull(WifiScanDetail.encodeMloLinks(Collections.emptyList()));
    }
}
