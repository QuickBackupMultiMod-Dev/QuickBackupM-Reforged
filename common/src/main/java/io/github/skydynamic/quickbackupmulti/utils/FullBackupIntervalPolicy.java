package io.github.skydynamic.quickbackupmulti.utils;

import io.github.skydynamic.increment.storage.lib.database.StorageInfo;

import java.util.List;

/**
 * Decides when the periodic full backup is due.
 *
 * <p>The decision counts the incremental backups made <em>after</em> the newest full backup, not the
 * total number of incremental rows. The total is exactly what prune keeps rewriting: with
 * {@code maxAmount} 72 and {@code fullBackupInterval} 5 the count hovered between 72 and 75, only 75
 * is divisible by 5, so a full backup fired after almost every prune round — 11 to 13 of them a day —
 * and the moment it fired drifted with however many rows that round happened to delete (issue #62).
 *
 * <p>Deliberately free of Minecraft types and of mod-wide static state so the decision can be
 * exercised directly by tests.
 */
public final class FullBackupIntervalPolicy {
    private FullBackupIntervalPolicy() {
    }

    /**
     * How many incremental backups in {@code storageInfoList} are newer than its newest full backup.
     *
     * <p>When the list holds no full backup at all every incremental counts, so a store whose full
     * backup rows were deleted converges back to one instead of never making another.
     *
     * <p>Relies on the row timestamps advancing with the wall clock: a clock that jumps back past the
     * newest full backup leaves this at {@code 0} until it catches up again.
     */
    public static long incrementalsSinceNewestFull(List<StorageInfo> storageInfoList) {
        if (storageInfoList == null || storageInfoList.isEmpty()) {
            return 0L;
        }
        long newestFull = storageInfoList.stream()
            .filter(it -> !it.getUseIncrementalStorage())
            .mapToLong(StorageInfo::getTimestamp)
            .max()
            .orElse(Long.MIN_VALUE);
        return storageInfoList.stream()
            .filter(StorageInfo::getUseIncrementalStorage)
            // Strictly newer: an incremental written in the same millisecond the newest full backup was
            // made is the one that full backup was made from, so it must not count a second time.
            .filter(it -> it.getTimestamp() > newestFull)
            .count();
    }

    /**
     * Whether {@code storageInfoList} has collected {@code interval} incremental backups since the
     * newest full backup.
     *
     * @param interval {@code fullBackupInterval} from the config; a non-positive value means the
     *                 periodic full backup is off and never due
     */
    public static boolean isDue(List<StorageInfo> storageInfoList, int interval) {
        if (interval < 1) {
            return false;
        }
        return incrementalsSinceNewestFull(storageInfoList) >= interval;
    }
}
