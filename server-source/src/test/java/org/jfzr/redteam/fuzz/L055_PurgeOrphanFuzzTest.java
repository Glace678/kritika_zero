/* 【模块职责】实弹验证 L055 硬删孤儿资产清理与未领邮件级联前置阻断守卫胶囊。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中对照基线漏洞与 L055_PurgeOrphanCleanupGuard 行为，零接触真实存档。
 * 【线程模型与不变量】单测独占临时目录并在 finally 清理；验证未领邮件 0 蒸发、无外键全表 0 孤儿残留及同账号存活角色 100% 完好。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后以 java -ea org.jfzr.redteam.fuzz.L055_PurgeOrphanFuzzTest 运行。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.redteam.guards.L055_PurgeOrphanCleanupGuard;
import org.jfzr.redteam.guards.L055_PurgeOrphanCleanupGuard.PurgeGuardResult;
import org.jfzr.redteam.guards.L055_PurgeOrphanCleanupGuard.PurgeOutcome;

public final class L055_PurgeOrphanFuzzTest {
  private L055_PurgeOrphanFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l055-purge-orphan-fuzz-");
    Path baselineDb = workDir.resolve("baseline_g7.db");
    Path mailGuardDb = workDir.resolve("mail_cascade_guard.db");
    Path fullOrphanDb = workDir.resolve("full_orphan_cleanup.db");
    Path minimalSchemaDb = workDir.resolve("minimal_schema.db");
    try {
      verifyBaselineG7OrphanLeakControl(baselineDb);
      verifyUnclaimedMailCascadeBlockedThenPurged(mailGuardDb);
      verifyFullNonFkOrphanCleanupAndSurvivorIsolation(fullOrphanDb);
      verifyMinimalSchemaSkipAndNotEligibleGuard(minimalSchemaDb);
      System.out.println(
          "L055_PURGE_ORPHAN_FUZZ_OK: baseline-g7-control, mail-gold/dia/attach-block-and-release, "
              + "full-non-fk-0-orphans, survivor-isolation, minimal-schema-skip, not-eligible");
    } finally {
      deleteDbFiles(baselineDb);
      deleteDbFiles(mailGuardDb);
      deleteDbFiles(fullOrphanDb);
      deleteDbFiles(minimalSchemaDb);
      Files.deleteIfExists(workDir);
    }
  }

  private static void verifyBaselineG7OrphanLeakControl(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      createEquipmentAndProtocolTables(db);
      long accId = new AccountDao(db).findOrCreate("l055_baseline_acc", "").id();
      CharacterDao dao = new CharacterDao(db);
      CharacterDao.Character expired = dao.create(accId, 0, "l055_g7_victim", 1);
      require(expired != null, "seed baseline character failed");
      setDeleteAt(db, expired.id(), LocalDateTime.now().minusHours(2).toString());

      execUpdate(
          db,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id) "
              + "VALUES(?, 1, 0, 770001, 'ITM_G7_SWORD')",
          expired.id());
      execUpdate(
          db,
          "INSERT INTO character_protocol_customizing(character_id,part_type,mesh_index,color1_index,color2_index,source) "
              + "VALUES(?, 'HEAD', 1, 2, 3, 'g7')",
          expired.id());
      execUpdate(
          db,
          "INSERT INTO character_protocol_customizing_state(character_id,skin_index,source) "
              + "VALUES(?, 1, 'g7')",
          expired.id());

      int purged = dao.purgeExpiredByLogin("l055_baseline_acc");
      require(purged == 1, "baseline purgeExpiredByLogin expected 1, got " + purged);
      require(
          queryCount(db, "SELECT COUNT(*) FROM game_character WHERE id = ?", expired.id()) == 0,
          "baseline game_character must be deleted");
      require(
          queryCount(db, "SELECT COUNT(*) FROM character_inventory WHERE character_id = ?", expired.id())
              == 1,
          "G7 control: stock purgeExpiredByLogin leaves 1 character_inventory orphan");
      require(
          queryCount(
                  db,
                  "SELECT COUNT(*) FROM character_protocol_customizing WHERE character_id = ?",
                  expired.id())
              == 1,
          "G7 control: stock purgeExpiredByLogin leaves 1 character_protocol_customizing orphan");
      require(
          queryCount(
                  db,
                  "SELECT COUNT(*) FROM character_protocol_customizing_state WHERE character_id = ?",
                  expired.id())
              == 1,
          "G7 control: stock purgeExpiredByLogin leaves 1 character_protocol_customizing_state orphan");
    }
  }

  private static void verifyUnclaimedMailCascadeBlockedThenPurged(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      createMailEscrowTables(db);
      long accId = new AccountDao(db).findOrCreate("l055_mail_acc", "").id();
      CharacterDao dao = new CharacterDao(db);
      String past = LocalDateTime.now().minusHours(3).toString();
      String nowText = LocalDateTime.now().toString();

      // Case A: Unclaimed gold mail
      CharacterDao.Character goldRole = dao.create(accId, 0, "l055_mail_gold", 1);
      require(goldRole != null, "seed goldRole failed");
      setDeleteAt(db, goldRole.id(), past);
      execUpdate(
          db,
          "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity,claimed,deleted) "
              + "VALUES(?, 101, 'Auction Sold', 'gold payout', 1700000000, 50000, '', 0, 0, 0)",
          goldRole.id());

      PurgeGuardResult goldBlocked = runGuardTx(db, goldRole.id(), accId, nowText);
      require(
          goldBlocked.outcome() == PurgeOutcome.BLOCKED_BY_ESCROW_OR_MAIL,
          "unclaimed gold mail must block purge");
      require(
          goldBlocked.blockedSources().contains("track2_mail"),
          "blockedSources must contain track2_mail");
      require(
          queryCount(db, "SELECT COUNT(*) FROM game_character WHERE id = ?", goldRole.id()) == 1
              && queryCount(db, "SELECT COUNT(*) FROM track2_mail WHERE owner = ?", goldRole.id()) == 1,
          "unclaimed gold mail and character must stay intact (0 evaporation)");

      // Claim gold mail -> purge now succeeds
      execUpdate(db, "UPDATE track2_mail SET claimed = 1 WHERE owner = ?", goldRole.id());
      PurgeGuardResult goldPurged = runGuardTx(db, goldRole.id(), accId, nowText);
      require(goldPurged.purged() && goldPurged.deletedCharacterRows() == 1,
          "claimed gold mail role must purge cleanly");
      require(
          queryCount(db, "SELECT COUNT(*) FROM game_character WHERE id = ?", goldRole.id()) == 0
              && queryCount(db, "SELECT COUNT(*) FROM track2_mail WHERE owner = ?", goldRole.id()) == 0,
          "claimed gold mail role and cascaded mail must be removed after purge");

      // Case B: Unclaimed dia via mail_currency_meta
      CharacterDao.Character diaRole = dao.create(accId, 1, "l055_mail_dia", 1);
      require(diaRole != null, "seed diaRole failed");
      setDeleteAt(db, diaRole.id(), past);
      execUpdate(
          db,
          "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity,claimed,deleted) "
              + "VALUES(?, 102, 'Dia Refund', 'dia payout', 1700000001, 0, '', 0, 0, 0)",
          diaRole.id());
      long diaMailId =
          queryLong(db, "SELECT id FROM track2_mail WHERE owner = ? AND milestone = 102", diaRole.id());
      execUpdate(
          db,
          "INSERT INTO mail_currency_meta(mail_id,dia,quartz) VALUES(?, 300, 0)",
          diaMailId);

      PurgeGuardResult diaBlocked = runGuardTx(db, diaRole.id(), accId, nowText);
      require(
          diaBlocked.outcome() == PurgeOutcome.BLOCKED_BY_ESCROW_OR_MAIL
              && diaBlocked.blockedSources().contains("track2_mail"),
          "unclaimed dia mail must block purge");
      require(
          queryCount(db, "SELECT COUNT(*) FROM track2_mail WHERE owner = ?", diaRole.id()) == 1,
          "unclaimed dia mail must not evaporate");

      // Case C: Unclaimed HELD attachment via mail_attachments
      CharacterDao.Character attachRole = dao.create(accId, 2, "l055_mail_attach", 1);
      require(attachRole != null, "seed attachRole failed");
      setDeleteAt(db, attachRole.id(), past);
      execUpdate(
          db,
          "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity,claimed,deleted) "
              + "VALUES(?, 103, 'Returned Item', 'item return', 1700000002, 0, '', 0, 0, 0)",
          attachRole.id());
      long attachMailId =
          queryLong(
              db, "SELECT id FROM track2_mail WHERE owner = ? AND milestone = 103", attachRole.id());
      execUpdate(
          db,
          "INSERT INTO mail_attachments(mail_id,item_uid,origin_uid,item_id,item_row_id,grade,"
              + "durability,stack_count,enhance_level,tab,origin_slot,state) "
              + "VALUES(?, 99001, 99001, 'ITM_RETURNED', 1, 'RARE', 100.0, 1, 10, 0, 0, 'HELD')",
          attachMailId);

      PurgeGuardResult attachBlocked = runGuardTx(db, attachRole.id(), accId, nowText);
      require(
          attachBlocked.outcome() == PurgeOutcome.BLOCKED_BY_ESCROW_OR_MAIL
              && attachBlocked.blockedSources().contains("track2_mail"),
          "unclaimed HELD attachment mail must block purge");
      require(
          queryCount(db, "SELECT COUNT(*) FROM mail_attachments WHERE mail_id = ?", attachMailId) == 1,
          "HELD attachment must remain intact");

      execUpdate(db, "UPDATE track2_mail SET claimed = 1 WHERE id = ?", attachMailId);
      execUpdate(
          db, "UPDATE mail_attachments SET state = 'CLAIMED' WHERE mail_id = ?", attachMailId);
      PurgeGuardResult attachPurged = runGuardTx(db, attachRole.id(), accId, nowText);
      require(attachPurged.purged(), "claimed attachment role must purge cleanly");
    }
  }

  private static void verifyFullNonFkOrphanCleanupAndSurvivorIsolation(Path dbPath)
      throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      createEquipmentAndProtocolTables(db);
      createSocialAndGuildNonFkTables(db);

      long accId = new AccountDao(db).findOrCreate("l055_full_acc", "").id();
      CharacterDao dao = new CharacterDao(db);
      CharacterDao.Character expired = dao.create(accId, 0, "l055_expired_hero", 1);
      CharacterDao.Character survivor = dao.create(accId, 1, "l055_survivor_hero", 2);
      require(expired != null && survivor != null, "seed full test characters failed");
      setDeleteAt(db, expired.id(), LocalDateTime.now().minusHours(4).toString());

      seedFullNonFkData(db, expired.id(), 880100L, 5001L, 10001L, "peer_friend_a", survivor.name());
      seedFullNonFkData(db, survivor.id(), 880200L, 5002L, 10002L, "peer_friend_b", "other_peer");
      // Incoming friend relation from survivor pointing to expired character's name
      execUpdate(
          db,
          "INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) "
              + "VALUES(?, ?, 'FRIEND', 'to_expired', 1700000000)",
          survivor.id(),
          expired.name());

      String nowText = LocalDateTime.now().toString();
      PurgeGuardResult result = runGuardTx(db, expired.id(), accId, nowText);
      require(result.purged(), "full cleanup must return PURGED");
      require(result.deletedCharacterRows() == 1, "must delete exactly 1 game_character row");
      require(result.cleanedOrphanRows() > 0, "must report cleaned orphan rows > 0");

      try (Connection conn = db.open()) {
        Map<String, Integer> audit =
            L055_PurgeOrphanCleanupGuard.auditOrphanRowsForCharacter(conn, expired.id());
        for (Map.Entry<String, Integer> entry : audit.entrySet()) {
          require(
              entry.getValue() == 0,
              "orphan count must be 0 for " + entry.getKey() + ", got " + entry.getValue());
        }
      }

      // Expired character's item_serial is released and incoming friend row cleaned
      require(
          queryCount(db, "SELECT COUNT(*) FROM character_inventory WHERE item_serial = ?", 880100L)
              == 0,
          "expired item_serial must be released");
      require(
          queryCount(
                  db,
                  "SELECT COUNT(*) FROM p12_friend_relation WHERE target_name = ?",
                  expired.name())
              == 0,
          "incoming friend relation to expired character must be cleaned");

      // Survivor character on the same account must be 100% intact across all tables
      assertSurvivorIntact(db, survivor.id(), 880200L, 5002L);
    }
  }

  private static void verifyMinimalSchemaSkipAndNotEligibleGuard(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      long accId = new AccountDao(db).findOrCreate("l055_min_acc", "").id();
      CharacterDao dao = new CharacterDao(db);
      CharacterDao.Character active = dao.create(accId, 0, "l055_active", 1);
      CharacterDao.Character futurePending = dao.create(accId, 1, "l055_pending", 1);
      CharacterDao.Character expired = dao.create(accId, 2, "l055_min_expired", 1);
      require(active != null && futurePending != null && expired != null, "seed minimal failed");

      setDeleteAt(db, futurePending.id(), LocalDateTime.now().plusHours(24).toString());
      setDeleteAt(db, expired.id(), LocalDateTime.now().minusHours(1).toString());
      String nowText = LocalDateTime.now().toString();

      require(
          runGuardTx(db, active.id(), accId, nowText).outcome() == PurgeOutcome.NOT_ELIGIBLE,
          "active character must return NOT_ELIGIBLE");
      require(
          runGuardTx(db, futurePending.id(), accId, nowText).outcome() == PurgeOutcome.NOT_ELIGIBLE,
          "future delete_at character must return NOT_ELIGIBLE");
      PurgeGuardResult purged = runGuardTx(db, expired.id(), accId, nowText);
      require(
          purged.purged() && purged.deletedCharacterRows() == 1,
          "minimal schema purge must skip missing optional tables and succeed");
    }
  }

  private static void seedFullNonFkData(
      Database db,
      long charId,
      long itemSerial,
      long equipInstanceId,
      long playerSerial,
      String friendTarget,
      String guildInviterHint)
      throws Exception {
    execUpdate(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id) "
            + "VALUES(?, ?, 1, 0, ?, 'ITM_WEAPON')",
        equipInstanceId,
        charId,
        itemSerial);
    execUpdate(
        db,
        "INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(?, ?, 3)",
        equipInstanceId,
        charId);
    execUpdate(
        db,
        "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id) "
            + "VALUES(?, 'WEAPON', 1001, ?)",
        charId,
        equipInstanceId);
    execUpdate(
        db,
        "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) "
            + "VALUES(?, 'BASE', 'ATK', 120.0, 'test')",
        equipInstanceId);
    execUpdate(
        db,
        "INSERT INTO character_protocol_identity(character_id,player_serial,source) VALUES(?, ?, 'test')",
        charId,
        playerSerial);
    execUpdate(
        db,
        "INSERT INTO character_protocol_customizing(character_id,part_type,mesh_index,color1_index,color2_index,source) "
            + "VALUES(?, 'HEAD', 1, 1, 1, 'test')",
        charId);
    execUpdate(
        db,
        "INSERT INTO character_protocol_customizing_state(character_id,skin_index,source) VALUES(?, 2, 'test')",
        charId);
    execUpdate(
        db,
        "INSERT INTO character_protocol_skill(character_id,skill_id,bonus_point) VALUES(?, 'SK_01', 1)",
        charId);
    execUpdate(
        db,
        "INSERT INTO character_protocol_value(character_id,scope,field_path,value_type,value,source) "
            + "VALUES(?, 'ROLE', 'title', 'STR', 'Hero', 'test')",
        charId);
    execUpdate(
        db,
        "INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) "
            + "VALUES(?, ?, 'FRIEND', 'memo', 1700000000)",
        charId,
        friendTarget);
    execUpdate(
        db,
        "INSERT INTO p12_mentor_registration(character_id,actor_name,updated_at) VALUES(?, ?, 1700000000)",
        charId,
        guildInviterHint);
    execUpdate(
        db,
        "INSERT INTO p12_mentor_binding(mentor_id,apprentice_id,status,updated_at) VALUES(?, ?, 'ACTIVE', 1700000000)",
        charId,
        charId + 90000L);
    long bindingId =
        queryLong(db, "SELECT id FROM p12_mentor_binding WHERE mentor_id = ? LIMIT 1", charId);
    execUpdate(
        db,
        "INSERT INTO p12_mentor_milestone_log(binding_id,clear_key,points_delta,created_at) "
            + "VALUES(?, 'STAGE_1', 10, 1700000000)",
        bindingId);
    execUpdate(
        db,
        "INSERT INTO p12_mentor_reward_claim(mentor_id,apprentice_id,milestone_id,binding_id,claimed_at) "
            + "VALUES(?, ?, 'M1', ?, 1700000000)",
        charId,
        charId + 90000L,
        bindingId);
    execUpdate(
        db,
        "INSERT INTO p12_mentor_board(author_id,title,content,created_at) VALUES(?, 'hi', 'body', 1700000000)",
        charId);
    execUpdate(
        db,
        "INSERT INTO p12_mentor_penalty(character_id,penalty_expire_at,reason,updated_at) VALUES(?, 0, '', 1700000000)",
        charId);
    execUpdate(
        db,
        "INSERT INTO p12_mentor_cooldown(character_id,cooldown_until) VALUES(?, 0)",
        charId);
    execUpdate(
        db,
        "INSERT INTO character_novice_guild(character_id,state,updated_at) VALUES(?, 'JOINED', 1700000000)",
        charId);
    execUpdate(
        db,
        "INSERT INTO guild_application(guild_id,character_id,memo,created_at) VALUES(1, ?, '', 1700000000)",
        charId);
    execUpdate(
        db,
        "INSERT INTO guild_invitation(guild_id,character_id,inviter_id,created_at) VALUES(1, ?, ?, 1700000000)",
        charId,
        charId + 80000L);
    execUpdate(
        db,
        "INSERT INTO guild_boss_member_progress(guild_id,character_id,boss_point,updated_at) VALUES(1, ?, 50, 1700000000)",
        charId);
  }

  private static void assertSurvivorIntact(
      Database db, long survivorId, long survivorSerial, long survivorInstanceId) throws Exception {
    require(
        queryCount(db, "SELECT COUNT(*) FROM game_character WHERE id = ?", survivorId) == 1,
        "survivor game_character must remain");
    require(
        queryCount(
                db,
                "SELECT COUNT(*) FROM character_inventory WHERE character_id = ? AND item_serial = ?",
                survivorId,
                survivorSerial)
            == 1,
        "survivor character_inventory must remain");
    require(
        queryCount(db, "SELECT COUNT(*) FROM solo_enhance_blessing WHERE character_id = ?", survivorId)
            == 1,
        "survivor solo_enhance_blessing must remain");
    require(
        queryCount(db, "SELECT COUNT(*) FROM character_equipment WHERE character_id = ?", survivorId)
            == 1,
        "survivor character_equipment must remain");
    require(
        queryCount(
                db,
                "SELECT COUNT(*) FROM equipment_instance_status WHERE instance_id = ?",
                survivorInstanceId)
            == 1,
        "survivor equipment_instance_status must remain");
    require(
        queryCount(
                db,
                "SELECT COUNT(*) FROM character_protocol_identity WHERE character_id = ?",
                survivorId)
            == 1
            && queryCount(
                    db,
                    "SELECT COUNT(*) FROM character_protocol_customizing WHERE character_id = ?",
                    survivorId)
                == 1
            && queryCount(
                    db,
                    "SELECT COUNT(*) FROM character_protocol_customizing_state WHERE character_id = ?",
                    survivorId)
                == 1
            && queryCount(
                    db,
                    "SELECT COUNT(*) FROM character_protocol_skill WHERE character_id = ?",
                    survivorId)
                == 1
            && queryCount(
                    db,
                    "SELECT COUNT(*) FROM character_protocol_value WHERE character_id = ?",
                    survivorId)
                == 1,
        "all 5 survivor protocol tables must remain intact");
    require(
        queryCount(
                db,
                "SELECT COUNT(*) FROM p12_friend_relation WHERE character_id = ? AND target_name = 'peer_friend_b'",
                survivorId)
            == 1,
        "survivor own friend relation must remain intact");
    require(
        queryCount(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE mentor_id = ?", survivorId) == 1
            && queryCount(
                    db,
                    "SELECT COUNT(*) FROM p12_mentor_reward_claim WHERE mentor_id = ?",
                    survivorId)
                == 1
            && queryCount(
                    db,
                    "SELECT COUNT(*) FROM character_novice_guild WHERE character_id = ?",
                    survivorId)
                == 1
            && queryCount(
                    db,
                    "SELECT COUNT(*) FROM guild_boss_member_progress WHERE character_id = ?",
                    survivorId)
                == 1,
        "survivor mentor and guild non-FK rows must remain intact");
  }

  private static PurgeGuardResult runGuardTx(
      Database db, long charId, long accId, String nowText) throws SQLException {
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        PurgeGuardResult result =
            L055_PurgeOrphanCleanupGuard.purgeExpiredCharacterAtomically(
                conn, charId, accId, nowText);
        tx.execute("COMMIT");
        return result;
      } catch (Exception | Error failure) {
        tx.execute("ROLLBACK");
        throw failure;
      }
    }
  }

  private static void createEquipmentAndProtocolTables(Database db) throws SQLException {
    execDdl(
        db,
        "CREATE TABLE IF NOT EXISTS character_equipment ("
            + "character_id INTEGER NOT NULL,slot TEXT NOT NULL,equip_id INTEGER NOT NULL,"
            + "source TEXT,note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP,"
            + "instance_id INTEGER,PRIMARY KEY(character_id,slot))",
        "CREATE TABLE IF NOT EXISTS character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
            + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,"
            + "item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
            + "grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,"
            + "equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,"
            + "tab INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS equipment_instance_status("
            + "instance_id INTEGER NOT NULL,kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')),"
            + "status_key TEXT NOT NULL,value REAL NOT NULL,source TEXT NOT NULL,"
            + "PRIMARY KEY(instance_id,kind,status_key))",
        "CREATE TABLE IF NOT EXISTS character_protocol_identity("
            + "character_id INTEGER PRIMARY KEY,player_serial INTEGER NOT NULL UNIQUE CHECK(player_serial>0),"
            + "source TEXT NOT NULL,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
        "CREATE TABLE IF NOT EXISTS character_protocol_customizing("
            + "character_id INTEGER NOT NULL,part_type TEXT NOT NULL,mesh_index INTEGER NOT NULL,"
            + "color1_index INTEGER NOT NULL,color2_index INTEGER NOT NULL,source TEXT NOT NULL,"
            + "PRIMARY KEY(character_id,part_type))",
        "CREATE TABLE IF NOT EXISTS character_protocol_customizing_state("
            + "character_id INTEGER PRIMARY KEY,skin_index INTEGER NOT NULL,source TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS character_protocol_skill("
            + "oid INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,skill_id TEXT NOT NULL,"
            + "bonus_point INTEGER NOT NULL DEFAULT 0,bonus_cooldown REAL NOT NULL DEFAULT 0,"
            + "catalapis_consume_count INTEGER NOT NULL DEFAULT 0,overclock_point INTEGER NOT NULL DEFAULT 0,"
            + "UNIQUE(character_id,skill_id))",
        "CREATE TABLE IF NOT EXISTS character_protocol_value("
            + "character_id INTEGER NOT NULL,scope TEXT NOT NULL,field_path TEXT NOT NULL,"
            + "value_type TEXT NOT NULL,value TEXT NOT NULL,source TEXT NOT NULL,"
            + "PRIMARY KEY(character_id,scope,field_path))");
  }

  private static void createMailEscrowTables(Database db) throws SQLException {
    execDdl(
        db,
        "CREATE TABLE IF NOT EXISTS mail_currency_meta ("
            + "mail_id INTEGER PRIMARY KEY REFERENCES track2_mail(id) ON DELETE CASCADE,"
            + "sender_id INTEGER NOT NULL DEFAULT 0,sender_name TEXT NOT NULL DEFAULT '冒险者协会',"
            + "dia INTEGER NOT NULL DEFAULT 0 CHECK(dia>=0),"
            + "quartz INTEGER NOT NULL DEFAULT 0 CHECK(quartz>=0),"
            + "mail_kind TEXT NOT NULL DEFAULT 'SYSTEM',claimed_at INTEGER)",
        "CREATE TABLE IF NOT EXISTS mail_attachments ("
            + "attach_id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "mail_id INTEGER NOT NULL REFERENCES track2_mail(id) ON DELETE CASCADE,"
            + "item_uid INTEGER NOT NULL,origin_uid INTEGER NOT NULL,item_id TEXT NOT NULL,"
            + "item_row_id INTEGER NOT NULL,grade TEXT NOT NULL,durability REAL NOT NULL,"
            + "stack_count INTEGER NOT NULL CHECK(stack_count>0),"
            + "enhance_level INTEGER NOT NULL DEFAULT 0,option_choice TEXT,"
            + "tab INTEGER NOT NULL,origin_slot INTEGER NOT NULL,"
            + "state TEXT NOT NULL CHECK(state IN ('HELD','CLAIMED','RETURNED')))");
  }

  private static void createSocialAndGuildNonFkTables(Database db) throws SQLException {
    execDdl(
        db,
        "CREATE TABLE IF NOT EXISTS p12_friend_relation ("
            + "character_id INTEGER NOT NULL,target_name TEXT NOT NULL,relation_type TEXT NOT NULL,"
            + "memo TEXT NOT NULL DEFAULT '',updated_at INTEGER NOT NULL,"
            + "PRIMARY KEY(character_id,target_name))",
        "CREATE TABLE IF NOT EXISTS p12_mentor_registration ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
            + "actor_name TEXT NOT NULL,time_type INTEGER NOT NULL DEFAULT 0,"
            + "title TEXT NOT NULL DEFAULT '',message TEXT NOT NULL DEFAULT '',"
            + "active INTEGER NOT NULL DEFAULT 1,updated_at INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS p12_mentor_binding ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,regist_id INTEGER NOT NULL DEFAULT 0,"
            + "mentor_id INTEGER NOT NULL,apprentice_id INTEGER NOT NULL,"
            + "status TEXT NOT NULL DEFAULT 'PENDING',milestone_points INTEGER NOT NULL DEFAULT 0,"
            + "graduation_claimed INTEGER NOT NULL DEFAULT 0,updated_at INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS p12_mentor_milestone_log ("
            + "binding_id INTEGER NOT NULL,clear_key TEXT NOT NULL,points_delta INTEGER NOT NULL,"
            + "created_at INTEGER NOT NULL,PRIMARY KEY(binding_id,clear_key))",
        "CREATE TABLE IF NOT EXISTS p12_mentor_reward_claim ("
            + "mentor_id INTEGER NOT NULL,apprentice_id INTEGER NOT NULL,milestone_id TEXT NOT NULL,"
            + "binding_id INTEGER NOT NULL,claimed_at INTEGER NOT NULL,"
            + "PRIMARY KEY(mentor_id,apprentice_id,milestone_id))",
        "CREATE TABLE IF NOT EXISTS p12_mentor_board ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,author_id INTEGER NOT NULL,"
            + "parent_id INTEGER NOT NULL DEFAULT 0,title TEXT NOT NULL DEFAULT '',"
            + "content TEXT NOT NULL DEFAULT '',created_at INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS p12_mentor_penalty ("
            + "character_id INTEGER PRIMARY KEY,penalty_expire_at INTEGER NOT NULL DEFAULT 0,"
            + "reason TEXT NOT NULL DEFAULT '',updated_at INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS p12_mentor_cooldown ("
            + "character_id INTEGER PRIMARY KEY,cooldown_until INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS character_novice_guild ("
            + "character_id INTEGER PRIMARY KEY,state TEXT NOT NULL,updated_at INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS guild_application ("
            + "guild_id INTEGER NOT NULL,character_id INTEGER NOT NULL,memo TEXT NOT NULL DEFAULT '',"
            + "created_at INTEGER NOT NULL,PRIMARY KEY(guild_id,character_id))",
        "CREATE TABLE IF NOT EXISTS guild_invitation ("
            + "guild_id INTEGER NOT NULL,character_id INTEGER NOT NULL,inviter_id INTEGER NOT NULL,"
            + "created_at INTEGER NOT NULL,PRIMARY KEY(guild_id,character_id))",
        "CREATE TABLE IF NOT EXISTS guild_boss_member_progress ("
            + "guild_id INTEGER NOT NULL,character_id INTEGER NOT NULL,"
            + "boss_point INTEGER NOT NULL DEFAULT 0,updated_at INTEGER NOT NULL DEFAULT 0,"
            + "PRIMARY KEY(guild_id,character_id))");
  }

  private static void execDdl(Database db, String... statements) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static void execUpdate(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static void setDeleteAt(Database db, long charId, String deleteAt) throws SQLException {
    execUpdate(db, "UPDATE game_character SET delete_at = ? WHERE id = ?", deleteAt, charId);
  }

  private static int queryCount(Database db, String sql, Object... args) throws SQLException {
    return (int) queryLong(db, sql, args);
  }

  private static long queryLong(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void require(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError("L055_PurgeOrphanFuzzTest failed: " + message);
    }
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }
}
