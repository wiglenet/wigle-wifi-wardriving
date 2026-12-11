package net.wigle.wigleandroid.util;

import static org.junit.Assert.assertEquals;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Objects;

public class FileUtilityTest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void onlyUncompressedCsvsAreStray() throws Exception {
        for (final String name : Arrays.asList("20200125-00123.csv", "20200125-00123.csv.gz",
                "WigleWifi_20200125000000.csv.gz", "mmcmnc.sqlite", "errorstack_1.txt")) {
            folder.newFile(name);
        }
        final File subdirectory = folder.newFolder("app_kml");
        new File(subdirectory, "nested.csv").createNewFile();

        assertEquals(1, FileUtility.deleteStrayCsvs(folder.getRoot()));

        assertEquals(new HashSet<>(Arrays.asList("20200125-00123.csv.gz", "WigleWifi_20200125000000.csv.gz",
                        "mmcmnc.sqlite", "errorstack_1.txt", "app_kml")),
                new HashSet<>(Arrays.asList(Objects.requireNonNull(folder.getRoot().list()))));
        assertEquals(1, Objects.requireNonNull(subdirectory.list()).length);
    }
}
