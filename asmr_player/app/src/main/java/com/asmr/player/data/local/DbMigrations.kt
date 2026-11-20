package com.asmr.player.data.local

import androidx.room.migration.Migration

val MIGRATION_1_2 = Migration(1, 2) { db ->
    db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS `history_new` (
            `workId` INTEGER NOT NULL,
            `trackHash` TEXT NOT NULL,
            `workTitle` TEXT NOT NULL,
            `trackTitle` TEXT NOT NULL,
            `coverPath` TEXT NOT NULL,
            `positionMs` INTEGER NOT NULL,
            `durationMs` INTEGER NOT NULL,
            `updatedAt` INTEGER NOT NULL,
            PRIMARY KEY(`workId`)
        )
        """.trimIndent(),
    )
    db.execSQL(
        """
        INSERT OR REPLACE INTO `history_new`
        (`workId`, `trackHash`, `workTitle`, `trackTitle`, `coverPath`, `positionMs`, `durationMs`, `updatedAt`)
        SELECT `workId`, `trackHash`, `workTitle`, `trackTitle`, `coverPath`, `positionMs`, `durationMs`, `updatedAt` FROM `history`
        """.trimIndent(),
    )
    db.execSQL("DROP TABLE `history`")
    db.execSQL("ALTER TABLE `history_new` RENAME TO `history`")
    db.execSQL("CREATE INDEX IF NOT EXISTS `index_history_workId` ON `history` (`workId`)")
    db.execSQL("CREATE INDEX IF NOT EXISTS `index_history_updatedAt` ON `history` (`updatedAt`)")
}

val MIGRATION_2_3 = Migration(2, 3) { db ->
    db.execSQL("ALTER TABLE `downloads` ADD COLUMN `folders` TEXT NOT NULL DEFAULT ''")
    db.execSQL("ALTER TABLE `downloads` ADD COLUMN `scripts` TEXT NOT NULL DEFAULT ''")
    db.execSQL("ALTER TABLE `downloads` ADD COLUMN `scriptPath` TEXT NOT NULL DEFAULT ''")
}

val MIGRATION_3_4 = Migration(3, 4) { db ->
    db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS `downloads_new` (
            `trackHash` TEXT NOT NULL,
            `workId` INTEGER NOT NULL,
            `workTitle` TEXT NOT NULL,
            `trackTitle` TEXT NOT NULL,
            `coverPath` TEXT NOT NULL,
            `sourceUrl` TEXT NOT NULL,
            `fileName` TEXT NOT NULL,
            `localPath` TEXT NOT NULL,
            `folders` TEXT NOT NULL,
            `scripts` TEXT NOT NULL,
            `scriptPath` TEXT NOT NULL,
            `totalBytes` INTEGER NOT NULL,
            `downloadedBytes` INTEGER NOT NULL,
            `state` INTEGER NOT NULL,
            `createdAt` INTEGER NOT NULL,
            PRIMARY KEY(`trackHash`)
        )
        """.trimIndent(),
    )
    db.execSQL(
        """
        INSERT OR REPLACE INTO `downloads_new`
        (`trackHash`, `workId`, `workTitle`, `trackTitle`, `coverPath`, `sourceUrl`, `fileName`, `localPath`,
         `folders`, `scripts`, `scriptPath`, `totalBytes`, `downloadedBytes`, `state`, `createdAt`)
        SELECT `trackHash`, `workId`, `workTitle`, `trackTitle`, `coverPath`, `sourceUrl`, `fileName`, `localPath`,
               `folders`, `scripts`, `scriptPath`, `totalBytes`, `downloadedBytes`, `state`, `createdAt` FROM `downloads`
        """.trimIndent(),
    )
    db.execSQL("DROP TABLE `downloads`")
    db.execSQL("ALTER TABLE `downloads_new` RENAME TO `downloads`")
    db.execSQL("CREATE INDEX IF NOT EXISTS `index_downloads_workId` ON `downloads` (`workId`)")
    db.execSQL("CREATE INDEX IF NOT EXISTS `index_downloads_state` ON `downloads` (`state`)")
}

val MIGRATION_4_5 = Migration(4, 5) { db ->
    db.execSQL("ALTER TABLE `downloads` ADD COLUMN `localUri` TEXT NOT NULL DEFAULT ''")
    db.execSQL("UPDATE `downloads` SET `localUri` = `localPath` WHERE `localPath` LIKE 'content:%'")
    db.execSQL("UPDATE `downloads` SET `localPath` = '' WHERE `localPath` LIKE 'content:%'")
}

val MIGRATION_5_6 = Migration(5, 6) { db ->
    db.execSQL("ALTER TABLE `downloads` ADD COLUMN `errorMessage` TEXT NOT NULL DEFAULT ''")
}

val MIGRATION_6_7 = Migration(6, 7) { db ->
    db.execSQL("ALTER TABLE favorites ADD COLUMN status INTEGER NOT NULL DEFAULT 0")
}

val MIGRATION_8_9 = Migration(8, 9) { db ->
    db.execSQL("ALTER TABLE favorites ADD COLUMN hall INTEGER NOT NULL DEFAULT 0")
}

val MIGRATION_9_10 = Migration(9, 10) { db ->
    db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS `meta_translations` (
            `kind` TEXT NOT NULL,
            `source` TEXT NOT NULL,
            `translated` TEXT NOT NULL,
            `provider` TEXT NOT NULL,
            `updatedAt` INTEGER NOT NULL,
            PRIMARY KEY(`kind`, `source`)
        )
        """.trimIndent(),
    )
}

val MIGRATION_7_8 = Migration(7, 8) { db ->
    db.execSQL("ALTER TABLE history ADD COLUMN nsfw INTEGER NOT NULL DEFAULT 0")
    db.execSQL("ALTER TABLE downloads ADD COLUMN nsfw INTEGER NOT NULL DEFAULT 0")
}
