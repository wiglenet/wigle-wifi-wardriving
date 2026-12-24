package net.wigle.wigleandroid.model;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.Assert;
import org.junit.Test;

public class NetworkVendorTest {

    private static String vendor(final String wpsManufacturer, final String ouiVendor) {
        final OUI oui = mock(OUI.class);
        when(oui.getOui(anyString())).thenReturn(ouiVendor);
        final Network network = new Network("aa:bb:cc:dd:ee:ff", "net", 2412, "[ESS]", -50, NetworkType.WIFI);
        network.setWpsManufacturer(wpsManufacturer);
        return network.getOui(oui);
    }

    @Test
    public void prefersWpsManufacturer() {
        Assert.assertEquals("TP-Link", vendor("TP-Link", "Some OEM"));
        Assert.assertEquals("TP-Link", vendor("TP-Link", null));
        Assert.assertEquals("Netgear", vendor(null, "Netgear"));
        Assert.assertEquals("", vendor(null, null));
    }

    @Test
    public void chipMakersAreOnlyAFallback() {
        Assert.assertEquals("Netgear", vendor("Atheros Communications, Inc.", "Netgear"));
        Assert.assertEquals("Netgear", vendor("openwrt.org", "Netgear"));
        Assert.assertEquals("Broadcom", vendor("Broadcom", null));
        Assert.assertEquals("Netgear", vendor("Intel Corporation", "Netgear"));
        Assert.assertEquals("INTELBRAS", vendor("INTELBRAS", "Some OEM"));
    }
}
