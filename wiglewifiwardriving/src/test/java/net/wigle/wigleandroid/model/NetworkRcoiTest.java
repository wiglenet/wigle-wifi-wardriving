package net.wigle.wigleandroid.model;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.Properties;

public class NetworkRcoiTest {
    private static String describe(final String rcois) {
        final Properties entries = new Properties();
        entries.setProperty("5A03BA", "Wireless Broadband Alliance Ltd");
        entries.setProperty("BAA2D0", "Wireless Broadband Alliance Ltd");
        entries.setProperty("001BC5046", "Géant");
        entries.setProperty("AAAAAA", "Exactly twenty-eight letters");
        return network(rcois).describeRcois(new OUI(entries));
    }

    private static Network network(final String rcois) {
        final Network network = new Network("00:11:22:33:44:55", "test", 2412, "[ESS]", -50, NetworkType.WIFI);
        network.setRcois(rcois);
        return network;
    }

    @Test
    public void sameOwnerSharesALineAndLongNameIsShortened() {
        assertEquals("5A03BA0000 BAA2D00000 BAA2D02000 (Wireless Broadband Alliance\u2026)",
                describe("5A03BA0000 BAA2D00000 BAA2D02000"));
    }

    @Test
    public void ownersKeepOrderOfFirstAppearance() {
        assertEquals("5A03BA0000 BAA2D00000 (Wireless Broadband Alliance\u2026)\n001BC50460 (Géant)",
                describe("5A03BA0000 001BC50460 BAA2D00000"));
    }

    @Test
    public void nameAtLimitIsKept() {
        assertEquals("AAAAAA (Exactly twenty-eight letters)", describe("AAAAAA"));
    }

    @Test
    public void unknownOwnersShareALineWithoutAName() {
        assertEquals("FFFFFF EEEEEE\n001BC50460 (Géant)", describe("FFFFFF 001BC50460 EEEEEE"));
        assertEquals("5A03BA0000", network("5A03BA0000").describeRcois(null));
    }

    @Test
    public void noRcoisIsBlank() {
        assertEquals("", describe(null));
        assertEquals("", describe(""));
    }
}
