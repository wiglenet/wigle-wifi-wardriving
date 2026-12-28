package net.wigle.wigleandroid.model;

import android.content.res.AssetManager;

import net.wigle.wigleandroid.util.Logging;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

public final class OUI {
    private static final int[] PREFIX_LENGTHS = {9, 7, 6};

    private final Properties properties = new Properties();

    public OUI(final AssetManager assetManager) {
        try (InputStreamReader isr = new InputStreamReader(assetManager.open("oui.properties"), StandardCharsets.UTF_8)) {
            properties.load(isr);
            Logging.info("oui load complete");
        }
        catch (final IOException ex) {
            Logging.error("exception loading oui: " + ex, ex);
        }
    }

    OUI(final Properties entries) {
        properties.putAll(entries);
    }

    public String getOui(final String partial) {
        return properties.getProperty(partial);
    }

    /**
     * Find the most specific registry entry for an identifier: 36, 28, then 24-bit prefixes.
     * @param hex uppercase hex digits without separators, e.g. a MAC address or an RCOI
     * @return the registered organization, or null if there's no match
     */
    public String getLongestMatch(final String hex) {
        for (final int length : PREFIX_LENGTHS) {
            if (hex.length() >= length) {
                final String result = getOui(hex.substring(0, length));
                if (result != null) {
                    return result;
                }
            }
        }
        return null;
    }
}