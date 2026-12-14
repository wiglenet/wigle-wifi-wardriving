package net.wigle.wigleandroid.util;

import java.io.File;
import java.io.IOException;
import java.util.EnumMap;
import java.util.Map;

/**
 * Sizes up what the application keeps in its private storage, by kind.
 */
public final class StorageUsage {
    /** kinds of file, in display order */
    public enum Category {
        DATABASE,
        BACKUPS,
        UPLOADS,
        IMPORTS,
        CACHE,
        OTHER
    }

    private final Map<Category, Long> sizes = new EnumMap<>(Category.class);
    private long total = 0L;

    private StorageUsage() {
    }

    /**
     * Walks the whole directory: not for the main thread.
     * @param dataDir the application's data directory
     */
    public static StorageUsage measure(final File dataDir) {
        final StorageUsage usage = new StorageUsage();
        usage.addDirectory(dataDir, "");
        return usage;
    }

    public long getSize(final Category category) {
        final Long size = sizes.get(category);
        return size == null ? 0L : size;
    }

    public long getTotal() {
        return total;
    }

    private void addDirectory(final File directory, final String path) {
        final File[] children = directory.listFiles();
        if (children == null) {
            return;
        }
        for (final File child : children) {
            if (isLink(directory, child)) {
                continue;
            }
            final String childPath = path + child.getName();
            if (child.isDirectory()) {
                addDirectory(child, childPath + "/");
            } else {
                final long size = child.length();
                final Category category = categorize(childPath);
                sizes.put(category, getSize(category) + size);
                total += size;
            }
        }
    }

    private static boolean isLink(final File directory, final File child) {
        try {
            return !child.getCanonicalFile().equals(new File(directory.getCanonicalFile(), child.getName()));
        } catch (final IOException ex) {
            return true;
        }
    }

    /**
     * @param path a file's path, relative to the data directory
     */
    static Category categorize(final String path) {
        if (path.startsWith("cache/") || path.startsWith("code_cache/")) {
            return Category.CACHE;
        }
        // including SQLite's -wal, -shm, and -journal
        if (path.startsWith("databases/wiglewifi" + FileUtility.SQL_EXT)) {
            return Category.DATABASE;
        }
        if (path.startsWith("files/sqlite/")) {
            return Category.BACKUPS;
        }
        // CSVs aren't put in subdirectories
        if (path.startsWith("files/") && path.endsWith(FileUtility.CSV_GZ_EXT) && path.lastIndexOf('/') == 5) {
            return path.startsWith("files/" + FileUtility.WIWI_PREFIX) ? Category.UPLOADS : Category.IMPORTS;
        }
        return Category.OTHER;
    }
}
