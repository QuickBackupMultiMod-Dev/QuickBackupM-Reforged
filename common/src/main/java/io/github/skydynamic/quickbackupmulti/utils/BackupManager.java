package io.github.skydynamic.quickbackupmulti.utils;

import io.github.skydynamic.increment.storage.lib.database.Database;
import io.github.skydynamic.increment.storage.lib.database.DatabaseTables;
import io.github.skydynamic.increment.storage.lib.database.StorageInfo;
import io.github.skydynamic.quickbackupmulti.DatabaseCache;
import io.github.skydynamic.quickbackupmulti.QuickbackupmultiReforged;
import io.github.skydynamic.quickbackupmulti.config.PbsConfig;
import io.github.skydynamic.quickbackupmulti.config.PruneScheduleConfig;
import io.github.skydynamic.quickbackupmulti.database.DatabaseManager;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.filefilter.IOFileFilter;
import org.apache.commons.io.filefilter.NameFileFilter;
import org.apache.commons.io.filefilter.NotFileFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.github.skydynamic.quickbackupmulti.translate.Translate.tr;

public class BackupManager {
    private static final Logger logger = LoggerFactory.getLogger("Qbm-BackupManager");
    private static final IOFileFilter folderFilter = new NotFileFilter(new NameFileFilter(QuickbackupmultiReforged.getModConfig().getIgnoredFolders()));
    private static final IOFileFilter fileFilter = new NotFileFilter(new NameFileFilter(QuickbackupmultiReforged.getModConfig().getIgnoredFiles()));

    public static Path getBackupPath() {
        Path path = Path.of(QuickbackupmultiReforged.getModConfig().getStoragePath()).resolve(QuickbackupmultiReforged.getModContainer().getLevelId());
        if (!Files.exists(path) || !Files.isDirectory(path)) {
            try {
                Files.createDirectories(path);
            } catch (IOException e) {
                logger.error("Create backup path error: {}", e.getMessage());
            }
        }
        return path;
    }

    public static List<StorageInfo> getBackupsList() {
        List<StorageInfo> backupList;
        if (!QuickbackupmultiReforged.getModConfig().isCacheDatabase()) {
            backupList = QuickbackupmultiReforged.getDatabase()
                .getAllStorageInfo()
                .stream()
                .filter(StorageInfo::getUseIncrementalStorage)
                .toList();
        } else {
            backupList = DatabaseCache.getStorageInfoCaches();
        }
        return backupList;
    }

    public static List<StorageInfo> getSortedBackups() {
        return getBackupsList().stream()
            .sorted(Comparator.comparingLong(StorageInfo::getTimestamp))
            .toList();
    }

    public static StorageInfo getBackupByIndex(int index) {
        List<StorageInfo> backups = getSortedBackups();
        if (index < 1 || index > backups.size()) {
            return null;
        }
        return backups.get(index - 1);
    }

    public static int getBackupIndex(String name) {
        List<StorageInfo> backups = getSortedBackups();
        for (int i = 0; i < backups.size(); i++) {
            if (backups.get(i).getName().equals(name)) {
                return i + 1;
            }
        }
        return -1;
    }

    private static void storeFullBackup() {
        String name = FullBackupNames.of(
            QuickbackupmultiReforged.getModContainer().getLevelId(),
            System.currentTimeMillis());
        QuickbackupmultiReforged.getManager().fullStorage(
            name,
            "Full backup",
            QuickbackupmultiReforged.getModContainer().getCurrentSavePath().toFile(),
            fileFilter,
            folderFilter
        );
    }

    private static void makeFullBackup() {
        int interval = QuickbackupmultiReforged.getModConfig().getFullBackupInterval();
        // -1 is the "off" sentinel this method has always honoured. Any other non-positive value cannot
        // describe an interval either — 0 used to divide by zero — so it is treated as off as well.
        if (interval < 1) {
            return;
        }

        if (!getBackupPath().resolve("full").toFile().exists()) {
            logger.info("Do not have a full backup, make a full backup for future use...");
            storeFullBackup();
        } else {
            List<StorageInfo> storageInfoList = QuickbackupmultiReforged.getDatabase().getAllStorageInfo();
            List<StorageInfo> fullBackups = storageInfoList.stream().filter(it -> !it.getUseIncrementalStorage()).toList();
            // Count what was added since the newest full backup instead of the size of the store: prune
            // keeps the total near maxAmount, so `size % interval == 0` was true after almost every
            // prune round and the full backups drifted away from the configured interval (issue #62).
            if (FullBackupIntervalPolicy.isDue(storageInfoList, interval)) {
                // Room has to be made for the full backup that is about to be created, so prune down
                // to saveFullBackupCount - 1. Every removal drops the database row as well: deleting
                // only the directory used to leave the record behind, so the same (already deleted)
                // backup was picked as "oldest" on every later run and the rotation never advanced.
                pruneFullBackups(fullBackups, QuickbackupmultiReforged.getModConfig().getSaveFullBackupCount() - 1);
                logger.info("Make a full backup for future use...");
                storeFullBackup();
            }
        }
    }

    /**
     * Drop the oldest full backups until at most {@code keepCount} remain.
     *
     * <p>A full backup lives in two places: the {@code full/<name>} directory and a
     * {@code STORAGE_INFO} row. Removing only the directory leaves the row behind, and since the
     * rotation reads its candidates from the database the orphaned row is selected as "oldest"
     * again on every later run — the deletion silently no-ops on the missing directory, the count
     * never falls below the limit, and full backups grow without bound. So always drop both.
     *
     * <p>{@link io.github.skydynamic.increment.storage.lib.utils.StorageManager#deleteStorage} is
     * deliberately not used here: it is written for incremental backups and starts by reading the
     * backup's {@code FILE_HASH} row, which a full backup never has, so it would throw.
     */
    static void pruneFullBackups(List<StorageInfo> fullBackups, int keepCount) {
        for (StorageInfo fullBackup : FullBackupRotation.selectExpired(fullBackups, keepCount)) {
            logger.info("Delete oldest full backup: {}", fullBackup.getName());
            try {
                FileUtils.deleteDirectory(getBackupPath().resolve("full").resolve(fullBackup.getName()).toFile());
            } catch (IOException e) {
                // Still drop the database row: leaving it behind is what made the rotation loop
                // forever, and a stale row is worse than a stale directory.
                logger.error("delete oldest full backup failed: ", e);
            }
            QuickbackupmultiReforged.getDatabase().deleteTableValue(fullBackup.getName(), DatabaseTables.STORAGE_INFO);
            QuickbackupmultiReforged.getDatabase().deleteTableValue(fullBackup.getName(), DatabaseTables.FILE_HASH);
        }
    }

    public static void makeBackup(CommandSourceStack commandSource, String name, String desc) {
        makeBackup(commandSource, name, desc, false, "quickbackupmulti.make.start");
    }

    /**
     * Makes a backup, optionally announcing it in chat.
     *
     * @param notifyPlayers also send the start/finish/failure messages to every online player, which is
     *                      what a scheduled backup needs: it runs while people are playing and a lag spike
     *                      with no explanation is indistinguishable from a server problem
     * @param startMessageKey the message used while the backup runs, so a scheduled one can say so
     */
    public static void makeBackup(CommandSourceStack commandSource, String name, String desc,
                                  boolean notifyPlayers, String startMessageKey) {
        if (QuickbackupmultiReforged.getDatabase().storageExists(name)) {
            commandSource.sendSystemMessage(Component.nullToEmpty(tr("quickbackupmulti.make.fail_exists")));
            return;
        }
        long startTime = System.currentTimeMillis();
        try {
            MinecraftServer server = commandSource.getServer();
            report(server, commandSource, notifyPlayers, tr(startMessageKey));
            server.executeBlocking(() -> {
                server.saveEverything(true, true, true);
                for (ServerLevel serverLevel : server.getAllLevels()) {
                    if (serverLevel == null || serverLevel.noSave) continue;
                    serverLevel.noSave = true;
                }
            });

            QuickbackupmultiReforged.getManager().incrementalStorage(
                name,
                desc,
                QuickbackupmultiReforged.getModContainer().getCurrentSavePath().toFile(),
                fileFilter,
                folderFilter
            );

            long endTime = System.currentTimeMillis();
            double intervalTime = (endTime - startTime) / 1000.0;
            report(server, commandSource, notifyPlayers, tr("quickbackupmulti.make.success", intervalTime));

            server.executeBlocking(() -> {
                for (ServerLevel serverLevel : server.getAllLevels()) {
                    if (serverLevel == null || !serverLevel.noSave) continue;
                    serverLevel.noSave = false;
                }
            });
        } catch (Exception e) {
            logger.error("Make Backup Failed", e);
            report(commandSource.getServer(), commandSource, notifyPlayers, tr("quickbackupmulti.make.fail",  e.toString()));
        } finally {
            try {
                makeFullBackup();
            } catch (Exception e) {
                logger.error("Make full backup failed", e);
            }
        }
    }

    /**
     * Reports a backup milestone to the command source, and to every online player when asked.
     *
     * <p>The broadcast is queued onto the server thread rather than iterating connections from whatever
     * thread the schedule fired on.
     */
    private static void report(MinecraftServer server, CommandSourceStack commandSource, boolean notifyPlayers,
                               String message) {
        Component component = Component.nullToEmpty(message);
        commandSource.sendSystemMessage(component);
        if (!notifyPlayers) {
            return;
        }
        server.execute(() -> {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                player.sendSystemMessage(component);
            }
        });
    }

    public static void makeTempBackup() {
        logger.info("Make a temp backup...");
        QuickbackupmultiReforged.getManager().incrementalStorageTemp(
            QuickbackupmultiReforged.getModContainer().getCurrentSavePath().toFile(), fileFilter, folderFilter
        );
        logger.info("Make a temp backup success.");
    }

    public static boolean deleteBackup(CommandSourceStack commandSource, String name) {
        if (QuickbackupmultiReforged.getDatabase().storageExists(name)) {
            QuickbackupmultiReforged.getManager().deleteStorage(name);
            return true;
        } else {
            return false;
        }
    }

    /**
     * Applies the PBS retention config to the scheduled backups.
     *
     * <p>Shared by the prune schedule and {@code /qb prune} so that "what would be deleted" and "what is
     * deleted" can never disagree — which is what made the prune behaviour in issue #60 impossible to
     * reproduce without waiting for a cron.
     *
     * @param dryRun report only; nothing is deleted and the database is left untouched
     * @return the backups that were (or would be) deleted, newest first
     */
    public static List<StorageInfo> pruneRegularBackups(CommandSourceStack commandSource, boolean dryRun) {
        PruneScheduleConfig scheduleConfig = QuickbackupmultiReforged.getModConfig().getPruneScheduleConfig();
        PbsConfig pbsConfig = scheduleConfig.getRegularBackup();
        PbsPrunePolicy.Result result = PbsPrunePolicy.selectExpired(
            pbsConfig,
            getBackupsList(),
            pruneZone(scheduleConfig.getTimezoneOverride()),
            System.currentTimeMillis()
        );

        if (result.droppedByMaxAmount() > 0) {
            // The options above already chose what to keep; dropping the older part of that choice is
            // almost never what a "monthly 6, yearly 2" config wants, so say so instead of silently
            // ignoring the retention settings.
            logger.warn(
                "Prune: maxAmount={} dropped {} backup(s) the hourly/daily/weekly/monthly/yearly options had " +
                    "selected. Set maxAmount to 0 to let the retention options decide by themselves.",
                pbsConfig.getMaxAmount(), result.droppedByMaxAmount());
        }

        if (!dryRun) {
            for (StorageInfo backup : result.expired()) {
                deleteBackup(commandSource, backup.getName());
            }
            if (!result.expired().isEmpty() && QuickbackupmultiReforged.getModConfig().isCacheDatabase()) {
                DatabaseCache.updateStorageInfoCaches();
            }
        }
        return result.expired();
    }

    /**
     * The zone the retention buckets are computed in.
     *
     * <p>{@code timezoneOverride} is user input from the config file; an invalid id used to throw out of
     * the scheduled prune job, which Quartz then reported as a failed run.
     */
    private static ZoneId pruneZone(String timezoneOverride) {
        if (timezoneOverride == null || timezoneOverride.isBlank()) {
            return ZoneId.systemDefault();
        }
        try {
            return ZoneId.of(timezoneOverride);
        } catch (DateTimeException e) {
            logger.warn("Invalid prune timezone '{}', falling back to the server default", timezoneOverride);
            return ZoneId.systemDefault();
        }
    }

    /**
     * Reconstruct a backup's files from the hash-deduplicated blob store into {@code targetRoot}.
     * This is the shared logic behind both restore (target = live world) and export (target = arbitrary directory).
     */
    private static boolean reconstructBackup(String name, Path targetRoot, RestoreExtraRunnable extraRunnable) {
        Map<String, String> hashMap = QuickbackupmultiReforged.getDatabase().getFileHashMap(name);
        try {
            int index = 0;
            for (Map.Entry<String, String> entry : hashMap.entrySet()) {
                String fileHash = entry.getKey();
                String fileName = entry.getValue();
                File hashFile;
                if (fileHash.startsWith("blog_temp")) {
                    hashFile = getBackupPath().resolve("blogs_temp").resolve(fileHash).toFile();
                } else {
                    String hashStart = fileHash.substring(0, 2);
                    hashFile = getBackupPath().resolve("blogs").resolve(hashStart).resolve(fileHash).toFile();
                }
                File targetDir = targetRoot.resolve(fileName).toFile();
                FileUtils.copyFile(hashFile, targetDir);

                index++;

                if (extraRunnable != null) {
                    extraRunnable.execute(hashMap.size(), index);
                }
            }
            return true;
        } catch (IOException e) {
            logger.error("Reconstruct backup failed", e);
            return false;
        }
    }

    public static boolean restoreBackup(String name, RestoreExtraRunnable extraRunnable) {
        Path savePath = QuickbackupmultiReforged.getModContainer().getCurrentSavePath();
        return reconstructBackup(name, savePath, extraRunnable);
    }

    public static boolean restoreBackup(String name) {
        return restoreBackup(name, null);
    }

    /**
     * Export (reconstruct) a backup into {@code targetDir} as plain world files.
     *
     * @return {@code true} on success, {@code false} if the backup does not exist or reconstruction failed.
     */
    public static boolean exportBackup(String name, Path targetDir) {
        if (!QuickbackupmultiReforged.getDatabase().storageExists(name)) {
            return false;
        }
        try {
            Files.createDirectories(targetDir);
        } catch (IOException e) {
            logger.error("Create export directory failed", e);
            return false;
        }
        return reconstructBackup(name, targetDir, null);
    }

    public static void deleteWorld(String worldName) {
        DatabaseManager databaseManager = new DatabaseManager(
            "QuickBackupMulti",
            QuickbackupmultiReforged.getModConfig().getStoragePath(),
            UUID.nameUUIDFromBytes(worldName.getBytes())
        );
        Database database = new Database(databaseManager);
        try {
            FileUtils.deleteDirectory(getBackupPath().toFile());
            List<StorageInfo> storageInfoList = database.getAllStorageInfo();
            for (StorageInfo storageInfo : storageInfoList) {
                database.deleteTableValue(storageInfo.getName(), DatabaseTables.FILE_HASH);
                database.deleteTableValue(storageInfo.getName(), DatabaseTables.STORAGE_INFO);
            }
        } catch (IOException e) {
            logger.error("Delete Failed", e);
        } finally {
            database.closeDatabase();
        }
    }

    @FunctionalInterface
    public interface RestoreExtraRunnable {
        void execute(int totalProgress, int currentProgress);
    }
}
