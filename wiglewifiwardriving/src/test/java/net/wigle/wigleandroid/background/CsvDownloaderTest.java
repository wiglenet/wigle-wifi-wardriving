package net.wigle.wigleandroid.background;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CsvDownloaderTest {
    @Test
    public void completeUnlessTooManyLinesFail() {
        assertTrue(CsvDownloader.isComplete(0, 0));
        assertTrue(CsvDownloader.isComplete(5000, 0));
        assertTrue(CsvDownloader.isComplete(10, 1));
        assertTrue(CsvDownloader.isComplete(9900, 100));
        assertFalse(CsvDownloader.isComplete(9899, 101));
        assertFalse(CsvDownloader.isComplete(10, 2));
        assertFalse(CsvDownloader.isComplete(1, 5000));
        assertFalse(CsvDownloader.isComplete(0, 1));
    }
}
