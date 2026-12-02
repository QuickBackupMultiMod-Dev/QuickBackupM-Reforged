package io.github.skydynamic.quickbackupmulti.utils;

import io.github.skydynamic.increment.storage.lib.database.StorageInfo;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FullBackupIntervalPolicyTest {
    private static StorageInfo fullBackup(String name, long timestamp) {
        return new StorageInfo(name, "Full backup", timestamp, false);
    }

    private static StorageInfo incremental(String name, long timestamp) {
        return new StorageInfo(name, "", timestamp, true);
    }

    /** Incrementals {@code from} (inclusive) to {@code to} (exclusive), one unit apart from {@code base}. */
    private static List<StorageInfo> incrementals(String prefix, long base, int from, int to) {
        List<StorageInfo> list = new ArrayList<>();
        for (int i = from; i < to; i++) {
            list.add(incremental(prefix + i, base + i));
        }
        return list;
    }

    @Test
    void notDueBeforeTheInterval() {
        List<StorageInfo> store = new ArrayList<>();
        store.add(fullBackup("full", 100));
        store.addAll(incrementals("inc", 200, 0, 4));

        assertEquals(4L, FullBackupIntervalPolicy.incrementalsSinceNewestFull(store));
        assertFalse(FullBackupIntervalPolicy.isDue(store, 5));
    }

    @Test
    void dueExactlyAtTheInterval() {
        List<StorageInfo> store = new ArrayList<>();
        store.add(fullBackup("full", 100));
        store.addAll(incrementals("inc", 200, 0, 5));

        assertEquals(5L, FullBackupIntervalPolicy.incrementalsSinceNewestFull(store));
        assertTrue(FullBackupIntervalPolicy.isDue(store, 5));
        assertFalse(FullBackupIntervalPolicy.isDue(store, 6));
    }

    @Test
    void countsFromTheNewestFullBackupOnly() {
        List<StorageInfo> store = new ArrayList<>();
        store.add(fullBackup("oldest", 100));
        store.addAll(incrementals("a", 200, 0, 10));
        store.add(fullBackup("newest", 500));
        store.addAll(incrementals("b", 600, 0, 2));

        // The ten incrementals that predate the newest full backup must not count any more.
        assertEquals(2L, FullBackupIntervalPolicy.incrementalsSinceNewestFull(store));
        assertFalse(FullBackupIntervalPolicy.isDue(store, 5));
    }

    @Test
    void everyFullBackupRestartsTheCount() {
        List<StorageInfo> store = new ArrayList<>();
        long clock = 100;
        int fullBackups = 0;

        for (int i = 0; i < 12; i++) {
            store.add(incremental("inc" + i, clock++));
            if (FullBackupIntervalPolicy.isDue(store, 3)) {
                store.add(fullBackup("full" + fullBackups, clock++));
                fullBackups++;
                assertEquals(0L, FullBackupIntervalPolicy.incrementalsSinceNewestFull(store),
                    "a fresh full backup has to leave nothing to count");
            }
        }

        assertEquals(4, fullBackups, "12 incrementals with interval 3 must produce 4 full backups");
    }

    /**
     * Issue #62. The reporter's store held 75 incremental rows — divisible by the configured interval of
     * 5, which is why the old {@code size % interval == 0} check matched — while only a couple of them
     * were newer than the newest full backup. Prune kept the total in the 72-75 range, so that check was
     * true after almost every prune round and the phase drifted with the number of rows each round
     * deleted.
     */
    @Test
    void reproducesIssue62() {
        List<StorageInfo> store = new ArrayList<>(incrementals("old", 1_000, 0, 73));
        store.add(fullBackup("latest-full", 2_000));
        store.addAll(incrementals("new", 2_100, 0, 2));

        long incrementalCount = store.stream().filter(StorageInfo::getUseIncrementalStorage).count();
        assertEquals(75L, incrementalCount);
        assertEquals(0L, incrementalCount % 5, "the old check reported a full backup here");

        assertEquals(2L, FullBackupIntervalPolicy.incrementalsSinceNewestFull(store));
        assertFalse(FullBackupIntervalPolicy.isDue(store, 5),
            "only two backups were made since the newest full one, so none is due");
    }

    /**
     * The same loop end to end: 60 scheduled backups, interval 5, and a prune after every full backup
     * that trims the incrementals back to the newest 12 (the reporter's {@code maxAmount}). The old
     * check kept firing because the trimmed total stayed divisible by 5.
     */
    @Test
    void pruningRowsCannotMakeAFullBackupDue() {
        int interval = 5;
        List<StorageInfo> store = new ArrayList<>();
        long clock = 1_000;
        int fullBackups = 0;

        for (int i = 0; i < 60; i++) {
            store.add(incremental("inc" + i, clock++));
            if (FullBackupIntervalPolicy.isDue(store, interval)) {
                store.add(fullBackup("full" + fullBackups, clock++));
                fullBackups++;
            }
            pruneOldestIncrementals(store, 12);
        }

        assertEquals(12, fullBackups, "60 incrementals with interval 5 must produce 12 full backups");
    }

    @Test
    void countsEveryIncrementalWhenNoFullBackupExists() {
        List<StorageInfo> store = new ArrayList<>(incrementals("inc", 1_000, 0, 4));

        assertEquals(4L, FullBackupIntervalPolicy.incrementalsSinceNewestFull(store));
        assertFalse(FullBackupIntervalPolicy.isDue(store, 5));

        store.add(incremental("inc4", 1_004));
        assertTrue(FullBackupIntervalPolicy.isDue(store, 5),
            "a store whose full backups were deleted has to converge back to one");
    }

    @Test
    void nonPositiveIntervalIsNeverDue() {
        List<StorageInfo> store = new ArrayList<>();
        store.add(fullBackup("full", 100));
        store.addAll(incrementals("inc", 200, 0, 50));

        assertFalse(FullBackupIntervalPolicy.isDue(store, 0));
        assertFalse(FullBackupIntervalPolicy.isDue(store, -1));
        assertFalse(FullBackupIntervalPolicy.isDue(store, Integer.MIN_VALUE));
    }

    @Test
    void toleratesEmptyAndNullInput() {
        assertEquals(0L, FullBackupIntervalPolicy.incrementalsSinceNewestFull(null));
        assertEquals(0L, FullBackupIntervalPolicy.incrementalsSinceNewestFull(List.of()));
        assertFalse(FullBackupIntervalPolicy.isDue(null, 5));
        assertFalse(FullBackupIntervalPolicy.isDue(List.of(), 5));
    }

    @Test
    void incrementalAtTheSameTimestampAsTheNewestFullIsNotCounted() {
        List<StorageInfo> store = new ArrayList<>();
        store.add(incremental("made-before-the-full", 100));
        store.add(fullBackup("full-made-from-it", 100));

        assertEquals(0L, FullBackupIntervalPolicy.incrementalsSinceNewestFull(store));
        assertFalse(FullBackupIntervalPolicy.isDue(store, 1));
    }

    /** Drops the oldest incrementals until {@code keep} remain, the way prune's {@code maxAmount} does. */
    private static void pruneOldestIncrementals(List<StorageInfo> store, int keep) {
        List<StorageInfo> incrementals = store.stream()
            .filter(StorageInfo::getUseIncrementalStorage)
            .sorted(Comparator.comparingLong(StorageInfo::getTimestamp))
            .toList();
        if (incrementals.size() <= keep) {
            return;
        }
        store.removeAll(incrementals.subList(0, incrementals.size() - keep));
    }
}
