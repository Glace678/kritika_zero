package org.jfzr.feature.p5;

import org.jfzr.data.Database;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Idempotent SQLite persistence schema manager for Phase 5 (S03) features.
 * Caches initialization per Database instance using a WeakHashMap so high-frequency
 * traffic incurs zero redundant DDL statements while supporting isolated test databases.
 */
public final class P5FeatureSchema {

    private static final Set<Database> INITIALIZED_DATABASES =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    private static final String[] DDL_STATEMENTS = new String[]{
            """
            CREATE TABLE IF NOT EXISTS p5_pet_auto_food (
                character_id     INTEGER PRIMARY KEY,
                pet_food_item_id TEXT    NOT NULL,
                updated_at       INTEGER NOT NULL
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS p5_item_lock_state (
                character_id     INTEGER NOT NULL,
                oid_item         INTEGER NOT NULL,
                is_equipped      INTEGER NOT NULL,
                tap_index        INTEGER NOT NULL,
                slot_index       INTEGER NOT NULL,
                is_locked        INTEGER NOT NULL,
                lock_change_type INTEGER NOT NULL,
                updated_at       INTEGER NOT NULL,
                PRIMARY KEY (character_id, oid_item)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS p5_avatar_quick_slots (
                character_id INTEGER NOT NULL,
                preset_index INTEGER NOT NULL,
                equip_part   INTEGER NOT NULL,
                item_serial  INTEGER NOT NULL,
                bag_slot     INTEGER NOT NULL,
                updated_at   INTEGER NOT NULL,
                PRIMARY KEY (character_id, preset_index, equip_part)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS p5_collection_bookmarks (
                character_id    INTEGER NOT NULL,
                collection_id   TEXT    NOT NULL,
                collection_hash INTEGER NOT NULL,
                is_bookmarked   INTEGER NOT NULL,
                updated_at      INTEGER NOT NULL,
                PRIMARY KEY (character_id, collection_id)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS p5_social_block_list (
                character_id      INTEGER NOT NULL,
                target_name       TEXT    NOT NULL,
                oid_block         INTEGER NOT NULL,
                target_player_oid INTEGER NOT NULL,
                target_class_name TEXT    NOT NULL,
                target_level      INTEGER NOT NULL,
                memo              TEXT    NOT NULL DEFAULT '',
                created_at        INTEGER NOT NULL,
                updated_at        INTEGER NOT NULL,
                PRIMARY KEY (character_id, target_name)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS p5_social_memos (
                character_id INTEGER NOT NULL,
                target_name  TEXT    NOT NULL,
                memo         TEXT    NOT NULL,
                updated_at   INTEGER NOT NULL,
                PRIMARY KEY (character_id, target_name)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS p5_bank_gold (
                account_id    INTEGER NOT NULL,
                character_id  INTEGER NOT NULL,
                bank_category INTEGER NOT NULL,
                gold          INTEGER NOT NULL DEFAULT 0 CHECK (gold >= 0),
                updated_at    INTEGER NOT NULL,
                PRIMARY KEY (account_id, character_id, bank_category)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS p5_world_boss_state (
                season_index       INTEGER PRIMARY KEY,
                boss_level         INTEGER NOT NULL,
                weakness           INTEGER NOT NULL,
                weakness2          INTEGER NOT NULL,
                max_hp             INTEGER NOT NULL,
                current_hp         INTEGER NOT NULL,
                total_dealt_damage INTEGER NOT NULL,
                finish_player_id   TEXT    NOT NULL,
                finish_guild_oid   INTEGER NOT NULL,
                finish_class_type  INTEGER NOT NULL,
                is_overcome        INTEGER NOT NULL,
                start_epoch        INTEGER NOT NULL,
                end_epoch          INTEGER NOT NULL,
                updated_at         INTEGER NOT NULL
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS p5_world_boss_contributions (
                season_index INTEGER NOT NULL,
                character_id INTEGER NOT NULL,
                dealt_damage INTEGER NOT NULL DEFAULT 0,
                query_count  INTEGER NOT NULL DEFAULT 0,
                updated_at   INTEGER NOT NULL,
                PRIMARY KEY (season_index, character_id)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS p5_stage_interactive_npcs (
                character_id   INTEGER NOT NULL,
                stage_id       TEXT    NOT NULL,
                npc_serial     INTEGER NOT NULL,
                activate_owner INTEGER NOT NULL,
                press_count    INTEGER NOT NULL DEFAULT 1,
                updated_at     INTEGER NOT NULL,
                PRIMARY KEY (character_id, stage_id, npc_serial)
            )
            """
    };

    private P5FeatureSchema() {
    }

    public static void ensureSchema(Database database) throws SQLException {
        if (database == null || INITIALIZED_DATABASES.contains(database)) {
            return;
        }
        synchronized (INITIALIZED_DATABASES) {
            if (INITIALIZED_DATABASES.contains(database)) {
                return;
            }
            try {
                database.withWriteTxn(conn -> {
                    try (Statement stmt = conn.createStatement()) {
                        for (String ddl : DDL_STATEMENTS) {
                            stmt.execute(ddl);
                        }
                    }
                    seedDefaultWorldBossIfEmpty(conn);
                    return null;
                });
            } catch (IllegalStateException ex) {
                if (ex.getCause() instanceof SQLException sqlEx) {
                    throw sqlEx;
                }
                throw ex;
            }
            INITIALIZED_DATABASES.add(database);
        }
    }

    private static void seedDefaultWorldBossIfEmpty(Connection conn) throws SQLException {
        long nowSec = System.currentTimeMillis() / 1000L;
        long startEpoch = 1796774400L; // 2026-12-09T00:00:00Z
        long endEpoch = startEpoch + 7L * 86400L;
        String seedSql = """
                INSERT OR IGNORE INTO p5_world_boss_state (
                    season_index, boss_level, weakness, weakness2,
                    max_hp, current_hp, total_dealt_damage,
                    finish_player_id, finish_guild_oid, finish_class_type,
                    is_overcome, start_epoch, end_epoch, updated_at
                ) VALUES (1, 75, 2, 4, 5000000000, 3425000000, 1575000000, '', 0, 0, 0, ?, ?, ?)
                """;
        try (var ps = conn.prepareStatement(seedSql)) {
            ps.setLong(1, startEpoch);
            ps.setLong(2, endEpoch);
            ps.setLong(3, nowSec);
            ps.executeUpdate();
        }
    }
}
