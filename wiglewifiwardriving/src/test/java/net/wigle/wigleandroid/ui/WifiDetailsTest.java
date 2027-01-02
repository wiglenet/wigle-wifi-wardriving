package net.wigle.wigleandroid.ui;

import org.junit.Assert;
import org.junit.Test;

public class WifiDetailsTest {

    @Test
    public void deviceSkipsRepeats() {
        Assert.assertEquals("Technicolor XB8", WifiDetails.device("Technicolor", "XB8", null, "XB8"));
        Assert.assertEquals("HP LaserJet", WifiDetails.device("HP", null, null, "LaserJet"));
        Assert.assertEquals("", WifiDetails.device(null, null, null, null));
    }

    @Test
    public void namesStandardsAndWidths() {
        Assert.assertEquals("WiFi 6", WifiDetails.standard(6));
        Assert.assertEquals("WiFi 7", WifiDetails.standard(8));
        Assert.assertNull(WifiDetails.standard(0));
        Assert.assertEquals("320 MHz", WifiDetails.channelWidth(5));
        Assert.assertNull(WifiDetails.channelWidth(6));
    }
}
