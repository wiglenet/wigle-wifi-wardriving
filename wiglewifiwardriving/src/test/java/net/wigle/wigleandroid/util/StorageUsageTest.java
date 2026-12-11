package net.wigle.wigleandroid.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import net.wigle.wigleandroid.util.StorageUsage.Category;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;

public class StorageUsageTest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void categorizes() {
        assertEquals(Category.DATABASE, StorageUsage.categorize("databases/wiglewifi.sqlite"));
        assertEquals(Category.DATABASE, StorageUsage.categorize("databases/wiglewifi.sqlite-wal"));
        assertEquals(Category.OTHER, StorageUsage.categorize("databases/google_app_measurement.db"));
        assertEquals(Category.BACKUPS, StorageUsage.categorize("files/sqlite/backup-123.sqlite"));
        assertEquals(Category.OTHER, StorageUsage.categorize("files/mmcmnc.sqlite"));
        assertEquals(Category.UPLOADS, StorageUsage.categorize("files/WigleWifi_20200125000000.csv.gz"));
        assertEquals(Category.IMPORTS, StorageUsage.categorize("files/20200125-00123.csv.gz"));
        assertEquals(Category.OTHER, StorageUsage.categorize("files/app_kml/20200125-00123.kml"));
        assertEquals(Category.CACHE, StorageUsage.categorize("cache/20200125-00123.csv.gz"));
        assertEquals(Category.CACHE, StorageUsage.categorize("cache/filters/a.json"));
        assertEquals(Category.OTHER, StorageUsage.categorize("shared_prefs/WiglePrefs.xml"));
    }

    @Test
    public void measuresNestedFilesAndSkipsLinks() throws Exception {
        write("databases/wiglewifi.sqlite", 100);
        write("databases/wiglewifi.sqlite-wal", 10);
        write("files/WigleWifi_1.csv.gz", 20);
        write("files/app_kml/a.kml", 3);
        write("cache/filters/a.json", 4);
        final File elsewhere = folder.newFolder("elsewhere");
        Files.write(new File(elsewhere, "big").toPath(), new byte[1000]);
        Files.createSymbolicLink(new File(folder.getRoot(), "data/lib").toPath(), elsewhere.toPath());

        final StorageUsage usage = StorageUsage.measure(new File(folder.getRoot(), "data"));

        assertEquals(110, usage.getSize(Category.DATABASE));
        assertEquals(20, usage.getSize(Category.UPLOADS));
        assertEquals(0, usage.getSize(Category.IMPORTS));
        assertEquals(4, usage.getSize(Category.CACHE));
        assertEquals(3, usage.getSize(Category.OTHER));
        assertEquals(137, usage.getTotal());
    }

    private void write(final String path, final int size) throws Exception {
        final File file = new File(folder.getRoot(), "data/" + path);
        assertTrue(file.getParentFile().isDirectory() || file.getParentFile().mkdirs());
        Files.write(file.toPath(), new byte[size]);
    }
}
