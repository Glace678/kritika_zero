/* 【模块职责】回归验证 L003 切职提交后纯内存技能移除帧零回插、城镇 AOI 原始场景引用订阅与移动同步、以及全局 SkillBlessings 清理。
 * 【上游入口与下游输出】独立运行于临时 SQLite 与 EmbeddedChannel，串联 L003SkillMigrationEngine 与 L003PostCommitSync。
 * 【线程模型与不变量】单线程隔离库；不污染真实存档，结束后关闭 GameContext、批量写引擎并清理临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 L003 技能剥离、移除帧编码、AOI 订阅或战斗态清理后必须运行本测试。
 */

package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.combat.SkillBlessings;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.SkillActionsMigration;
import org.jfzr.data.dao.AwakeningProgressionDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.expansion.l003.L003PostCommitSync;
import org.jfzr.expansion.l003.L003SkillMigrationEngine;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L003PostCommitSyncTest {
  private static final int CLASS_BERSERKER = 2;
  private static final int CLASS_SWORD_DEMON = 3;
  private static int assertions = 0;

  private L003PostCommitSyncTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l003-post-commit-sync-");
    Path dbPath = tempDir.resolve("l003-sync.sqlite");
    Path resDir =
        Files.isDirectory(Path.of("resource-minimal"))
            ? Path.of("resource-minimal")
            : Path.of("../resource-minimal");
    ServerConfig config = buildConfig(dbPath, resDir);

    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      seedSchemaAndCatalog(db);
      SkillActionsMigration.apply(db);
      try (GameContext ctx = createGameContext(config, db)) {
        verifyRemovedSkillsNoDbReinsertAndOriginalOid(ctx);
        verifyTownAoiIntroducedAndMovementDelivery(ctx);
        verifyGlobalSkillBlessingsCleared(ctx);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
    System.out.println("L003_POST_COMMIT_SYNC_OK assertions=" + assertions);
  }

  @SuppressWarnings("unchecked")
  private static void verifyRemovedSkillsNoDbReinsertAndOriginalOid(GameContext ctx)
      throws Exception {
    Database db = ctx.database();
    long accId = ctx.accounts().findOrCreate("l003_skill_acc", "").id();
    CharacterDao.Character mainChar = ctx.characters().create(accId, 0, "SkillHero", CLASS_BERSERKER);
    int cid = Math.toIntExact(mainChar.id());

    seedStatusMeta(ctx, db, "BERSERKER");
    execSql(
        db,
        "INSERT OR REPLACE INTO character_progression(character_id,skill_points,updated_at)"
            + " VALUES(" + cid + ",30,'2026-01-01 00:00:00')");
    execSql(
        db,
        "INSERT OR REPLACE INTO character_skill(character_id,skill_id,level,source,slot_order,created_at,updated_at) VALUES "
            + "(" + cid + ",'RoleSkill_Dash',1,'system',NULL,'2026-01-01','2026-01-01'),"
            + "(" + cid + ",'BK_DEFAULT_RAGE',1,'initial',1,'2026-01-01','2026-01-01'),"
            + "(" + cid + ",'BK_ACTIVE_SLASH',3,'learned',2,'2026-01-01','2026-01-01'),"
            + "(" + cid + ",'BK_NO_OID_SKILL',1,'legacy',NULL,'2026-01-01','2026-01-01')");
    execSql(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab)"
            + " VALUES (8100," + cid + ",0,0,91001,'ITEM_CLASS_VOUCHER',102,1,0,1)");

    long rageOid;
    long slashOid;
    try (Connection conn = db.open()) {
      AwakeningProgressionDao.setAwakened(conn, cid, true);
      AwakeningProgressionDao.setAwakeningPoints(conn, cid, 5);
      rageOid = (Long) SkillInstanceDao.value(conn, cid, "BK_DEFAULT_RAGE", 1).get("OidSkill");
      slashOid = (Long) SkillInstanceDao.value(conn, cid, "BK_ACTIVE_SLASH", 3).get("OidSkill");
    }
    check(rageOid > 0L && slashOid > 0L && rageOid != slashOid, "剥离前旧技能应已分配独立 OidSkill");
    check(
        countRows(db, "SELECT COUNT(*) FROM character_protocol_skill WHERE character_id=? AND skill_id='BK_NO_OID_SKILL'", cid) == 0,
        "未分配 oid 的旧技能剥离前不在 character_protocol_skill 中");

    var engine = new L003SkillMigrationEngine(db);
    L003SkillMigrationEngine.Result migrated =
        engine.migrate(
            new L003SkillMigrationEngine.Request(
                cid, CLASS_BERSERKER, CLASS_SWORD_DEMON, 8100L, "voucher-sync-oid-1"));

    check(
        Long.valueOf(rageOid).equals(migrated.removedSkillOids().get("BK_DEFAULT_RAGE")),
        "迁移结果应保留 BK_DEFAULT_RAGE 剥离前原始 OidSkill");
    check(
        Long.valueOf(slashOid).equals(migrated.removedSkillOids().get("BK_ACTIVE_SLASH")),
        "迁移结果应保留 BK_ACTIVE_SLASH 剥离前原始 OidSkill");
    check(
        !migrated.removedSkillOids().containsKey("BK_NO_OID_SKILL"),
        "未分配 oid 的旧技能不得出现在 removedSkillOids 快照中");

    EmbeddedChannel mainCh = new EmbeddedChannel();
    try {
      Session mainSession =
          buildTownSession(
              ctx, mainCh, "skill-main", "l003_skill_acc", accId, mainChar, 6001, "TownA", "Square", 10f, 10f);
      L003PostCommitSync.SyncRequest req =
          new L003PostCommitSync.SyncRequest(
              migrated.oldClassCode(),
              migrated.newClassCode(),
              migrated.spBefore(),
              migrated.spAfter(),
              migrated.removedSkills(),
              migrated.removedSkillOids(),
              migrated.grantedSkills(),
              List.of(1, 2),
              Map.of(1, "SD_DEFAULT_SLASH"),
              0,
              null,
              false,
              null,
              null,
              null,
              null,
              1_700_000_000_000L);
      L003PostCommitSync.afterCommit(ctx, mainSession, req);

      int oldProtoCount =
          countRows(
              db,
              "SELECT COUNT(*) FROM character_protocol_skill WHERE character_id=? AND skill_id LIKE 'BK_%'",
              cid);
      check(oldProtoCount == 0, "切职同步后 character_protocol_skill 中旧职业技能行数必须为 0，实际=" + oldProtoCount);

      Map<String, Map<String, Object>> level0BySkill = new LinkedHashMap<>();
      Map<String, Map<String, Object>> level1BySkill = new LinkedHashMap<>();
      for (Packet pkt : drain(mainCh)) {
        if (pkt.opcode() != L003PostCommitSync.OP_SKILL_LEVEL) {
          continue;
        }
        NativeWireCodec.Decoded decoded = ActorInventoryNativeCodec.decode(pkt.opcode(), pkt.body());
        List<Map<String, Object>> skills = (List<Map<String, Object>>) decoded.values().get("Skills");
        for (Map<String, Object> wrapper : skills) {
          Map<String, Object> skill = (Map<String, Object>) wrapper.get("Value");
          String id = (String) skill.get("Id");
          long level = ((Number) skill.get("Level")).longValue();
          if (level == 0L) {
            level0BySkill.put(id, skill);
          } else {
            level1BySkill.put(id, skill);
          }
        }
      }

      check(level0BySkill.size() == 2, "应仅下发 2 条带原始 oid 的等级 0 移除帧，实际=" + level0BySkill.size());
      check(
          Long.valueOf(rageOid).equals(level0BySkill.get("BK_DEFAULT_RAGE").get("OidSkill")),
          "BK_DEFAULT_RAGE 移除帧必须携带剥离前原始 OidSkill");
      check(
          Long.valueOf(slashOid).equals(level0BySkill.get("BK_ACTIVE_SLASH").get("OidSkill")),
          "BK_ACTIVE_SLASH 移除帧必须携带剥离前原始 OidSkill");
      check(
          !level0BySkill.containsKey("BK_NO_OID_SKILL"),
          "未分配 oid 的旧技能不得下发伪造 OidSkill 移除帧");
      check(
          level1BySkill.containsKey("SD_DEFAULT_SLASH"),
          "新职业默认技能 SD_DEFAULT_SLASH 应正常下发等级 1 技能帧");
    } finally {
      mainCh.finishAndReleaseAll();
    }
  }

  @SuppressWarnings("unchecked")
  private static void verifyTownAoiIntroducedAndMovementDelivery(GameContext ctx) throws Exception {
    Database db = ctx.database();
    long acc1 = ctx.accounts().findOrCreate("l003_aoi_main", "").id();
    long acc2 = ctx.accounts().findOrCreate("l003_aoi_peer", "").id();
    CharacterDao.Character mainChar = ctx.characters().create(acc1, 0, "AoiHero", CLASS_SWORD_DEMON);
    CharacterDao.Character peerChar = ctx.characters().create(acc2, 0, "AoiObserver", CLASS_BERSERKER);

    seedStatusMeta(ctx, db, "SWORD_DEMON");
    EmbeddedChannel mainCh = new EmbeddedChannel();
    EmbeddedChannel peerCh = new EmbeddedChannel();
    try {
      Session mainSession =
          buildTownSession(
              ctx, mainCh, "aoi-main", "l003_aoi_main", acc1, mainChar, 6101, "TownA", "Square", 10f, 10f);
      // 模拟玩家在城镇移动过：scenePosition 与初始 sceneIdentity 坐标不同
      mainSession.sceneIdentity(
          new RoleBusinessFrames.Scene(
              6101, 1, 1, "player", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, 7, false, true));
      Session peerSession =
          buildTownSession(
              ctx, peerCh, "aoi-peer", "l003_aoi_peer", acc2, peerChar, 6102, "TownA", "Square", 18f, 10f);

      SpatialAoiGrid.Scenes aoi = new SpatialAoiGrid.Scenes();
      aoi.update(mainSession);
      aoi.update(peerSession);

      AtomicLong clock = new AtomicLong(1_000_000_000L);
      VillagePositionStream positionStream =
          new VillagePositionStream(ctx.sessions(), ctx::sendPacket, clock::get, 10.0);

      L003PostCommitSync.SyncRequest req =
          new L003PostCommitSync.SyncRequest(
              "BERSERKER",
              "SWORD_DEMON",
              20,
              30,
              List.of(),
              Map.of(),
              List.of(),
              List.of(),
              Map.of(),
              0,
              null,
              false,
              null,
              null,
              aoi,
              positionStream,
              1_700_000_000_000L);
      L003PostCommitSync.SyncResult syncResult = L003PostCommitSync.afterCommit(ctx, mainSession, req);
      check(syncResult.aoiNotifiedPeers() == 1, "同村观察者应被通知 1 次");

      List<Packet> initialPeerFrames = drain(peerCh);
      check(initialPeerFrames.size() == 3, "观察者应收到销毁/重建/定位 3 帧");
      check(initialPeerFrames.get(0).opcode() == L003PostCommitSync.OP_DESTROY_ACTORS, "第 1 帧为销毁帧");
      check(initialPeerFrames.get(1).opcode() == 0x5EEB, "第 2 帧为 otherPlayer 重建帧");
      check(initialPeerFrames.get(2).opcode() == L003PostCommitSync.OP_POSITION_SYNC, "第 3 帧为定位帧");

      // 关键回归断言：不手动补调 introduced，直接移动目标角色，验证 broadcastTownAoi 已成功建立 AOI 位置订阅
      float[] movedPos = new float[] {16f, 0f, 14f};
      mainSession.scenePosition(movedPos);
      clock.addAndGet(250_000_000L);
      positionStream.changed(mainSession);
      peerCh.advanceTimeBy(500, TimeUnit.MILLISECONDS);
      peerCh.runScheduledPendingTasks();

      List<Packet> moveFrames = drain(peerCh);
      boolean deliveredMovedPos = false;
      for (Packet pkt : moveFrames) {
        if (pkt.opcode() != L003PostCommitSync.OP_POSITION_SYNC) {
          continue;
        }
        NativeWireCodec.Decoded decoded = StageLifecycleNativeCodec.decode(pkt.opcode(), pkt.body());
        List<Map<String, Object>> positions = (List<Map<String, Object>>) decoded.values().get("Positions");
        for (Map<String, Object> entry : positions) {
          Map<String, Object> val = entry.containsKey("Value") ? (Map<String, Object>) entry.get("Value") : entry;
          long serial = ((Number) val.get("Serial")).longValue();
          Map<String, Object> pos = (Map<String, Object>) val.get("Position");
          float px = ((Number) pos.get("X")).floatValue();
          float pz = ((Number) pos.get("Z")).floatValue();
          if (serial == 6101L && Math.abs(px - 16f) < 0.01f && Math.abs(pz - 14f) < 0.01f) {
            deliveredMovedPos = true;
          }
        }
      }
      check(deliveredMovedPos, "切职广播后目标角色移动必须持续送达同村观察者");

      boolean introducedOk =
          positionStream.introduced(
              peerSession,
              mainSession,
              mainSession.sceneIdentity(),
              mainSession.scenePosition(),
              mainSession.sceneDirection());
      check(introducedOk, "传入原始 clientSession.sceneIdentity() 调用 introduced 必须返回 true");
    } finally {
      mainCh.finishAndReleaseAll();
      peerCh.finishAndReleaseAll();
    }
  }

  private static void verifyGlobalSkillBlessingsCleared(GameContext ctx) throws Exception {
    Database db = ctx.database();
    long accId = ctx.accounts().findOrCreate("l003_bless_acc", "").id();
    CharacterDao.Character mainChar = ctx.characters().create(accId, 0, "BlessHero", CLASS_SWORD_DEMON);
    int cid = Math.toIntExact(mainChar.id());

    seedStatusMeta(ctx, db, "SWORD_DEMON");
    EmbeddedChannel mainCh = new EmbeddedChannel();
    try {
      Session mainSession =
          buildTownSession(
              ctx, mainCh, "bless-main", "l003_bless_acc", accId, mainChar, 6201, "TownA", "Square", 10f, 10f);

      // 构造挂在独立 StageCombatState 上的测试祝福并注册到全局 SkillBlessings.ACTIVE（不依赖当前 stageRoom）
      StageCombatState detachedCombat = new StageCombatState();
      SkillBlessings blessing = new SkillBlessings(detachedCombat, mainSession);
      Method registerMethod = SkillBlessings.class.getDeclaredMethod("register");
      registerMethod.setAccessible(true);
      registerMethod.invoke(blessing);

      Method activeCountMethod = SkillBlessings.class.getDeclaredMethod("activeCount", int.class);
      activeCountMethod.setAccessible(true);
      int beforeCount = (Integer) activeCountMethod.invoke(null, cid);
      check(beforeCount == 1, "切职前角色应挂载 1 条活跃全局 SkillBlessings，实际=" + beforeCount);

      L003PostCommitSync.SyncRequest req =
          new L003PostCommitSync.SyncRequest(
              "BERSERKER",
              "SWORD_DEMON",
              20,
              30,
              List.of(),
              Map.of(),
              List.of(),
              List.of(),
              Map.of(),
              0,
              null,
              false,
              null,
              null,
              null,
              null,
              1_700_000_000_000L);
      L003PostCommitSync.afterCommit(ctx, mainSession, req);
      mainCh.runPendingTasks();

      int afterCount = (Integer) activeCountMethod.invoke(null, cid);
      check(afterCount == 0, "切职提交同步后 SkillBlessings 全局表必须清空为 0，实际=" + afterCount);
    } finally {
      SkillBlessings.clearForCharacter(cid);
      mainCh.finishAndReleaseAll();
    }
  }

  private static Session buildTownSession(
      GameContext ctx,
      EmbeddedChannel channel,
      String id,
      String account,
      long accountId,
      CharacterDao.Character character,
      int serial,
      String stage,
      String sector,
      float x,
      float z) {
    Session session = new Session(id, channel, Stage.GAME);
    session.account(account);
    session.accountId(accountId);
    session.selectCharacter(character);
    session.playerSerial(serial);
    session.villageEntry(true);
    session.identityFrameSent(true);
    session.currentStage(stage);
    session.combatSector(sector);
    session.scenePosition(new float[] {x, 0f, z});
    session.sceneDirection(new float[] {0f, 0f, 1f});
    session.combatPlayerHp(1000.0);
    session.sceneIdentity(
        new RoleBusinessFrames.Scene(
            serial, 1, 1, "player", x, 0f, z, 0f, 0f, 1f, 1f, 1f, 1f, 7, false, true));
    ctx.sessions().add(session);
    return session;
  }

  private static void seedStatusMeta(GameContext ctx, Database db, String classCode)
      throws Exception {
    var calcKeys =
        ctx.playerStatuses().calculate(classCode, 1, ctx.equipment().snapshot(0)).values().keySet();
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT OR IGNORE INTO role_protocol_status_type(status_key, status_type) VALUES (?, 'Float')")) {
      for (String key : calcKeys) {
        ps.setString(1, key);
        ps.executeUpdate();
      }
    }
  }

  private static void seedSchemaAndCatalog(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      String ddl = """
          CREATE TABLE IF NOT EXISTS ClassInfo(
            row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT,
            ActionListId TEXT, StageDefaultActionId TEXT, VillageDefaultActionId TEXT,
            DefaultCustomizing_SelectedSkinColorIndex INTEGER DEFAULT 0,
            DefaultActionList TEXT, DefaultAction TEXT, DefaultStage TEXT,
            EquipCategories TEXT DEFAULT 'WEAPON', BaseStatusId TEXT DEFAULT '',
            IsCreateableClass TEXT DEFAULT 'false', DefaultSkills TEXT DEFAULT '', InitialSkills TEXT DEFAULT '');
          INSERT OR REPLACE INTO ClassInfo(
            row_id,Id,ClassType,ActionListId,StageDefaultActionId,VillageDefaultActionId,
            DefaultActionList,DefaultAction,DefaultStage,DefaultSkills,InitialSkills) VALUES
            (2,'BERSERKER','2','WARRIOR','Stand','Stand','WarriorActionList','Stand','TownA','BK_DEFAULT_RAGE',''),
            (3,'SWORD_DEMON','3','WARRIOR','Stand','Stand','SwordDemonActionList','Stand','TownA','SD_DEFAULT_SLASH','');
          CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT);
          CREATE TABLE IF NOT EXISTS character_equipment(
            character_id INTEGER NOT NULL, slot TEXT NOT NULL, equip_id INTEGER NOT NULL,
            source TEXT, note TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP,
            instance_id INTEGER, PRIMARY KEY(character_id,slot));
          CREATE TABLE IF NOT EXISTS item_detail(
            equip_id INTEGER PRIMARY KEY, item_def_id TEXT NOT NULL, name_key TEXT, name_cn TEXT,
            icon_path TEXT, mesh_path TEXT, item_level INTEGER, grade TEXT, equip_category TEXT,
            equip_part TEXT, base_status_id TEXT, drop_model_category TEXT, attack_power REAL,
            uid_lo INTEGER, uid_mid INTEGER, uid_hi INTEGER, src_file TEXT, note TEXT,
            updated_at TEXT DEFAULT CURRENT_TIMESTAMP);
          CREATE TABLE IF NOT EXISTS character_inventory(
            id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL DEFAULT 0,
            item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER DEFAULT 0,
            item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'LOW',
            durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0,
            enhance_level INTEGER NOT NULL DEFAULT 0, created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0);
          CREATE TABLE IF NOT EXISTS equipment_instance_status(
            instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL,
            value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id,kind,status_key));
          CREATE TABLE IF NOT EXISTS equipment_level_status(
            level INTEGER NOT NULL, status_key TEXT NOT NULL, factor REAL NOT NULL,
            source TEXT NOT NULL, PRIMARY KEY(level,status_key));
          CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER PRIMARY KEY, attack_power REAL);
          CREATE TABLE IF NOT EXISTS weapon_display_config(
            equip_id INTEGER PRIMARY KEY, panel_attack_power REAL NOT NULL,
            source TEXT NOT NULL, updated_at TEXT DEFAULT CURRENT_TIMESTAMP);
          CREATE TABLE IF NOT EXISTS character_equipment_visibility(
            character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL,
            hidden INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id,slot_key));
          CREATE TABLE IF NOT EXISTS ItemInfo(
            row_id INTEGER PRIMARY KEY, Id TEXT, EquipPosition TEXT, InventoryTab TEXT,
            Grade TEXT, LimitLevel INTEGER DEFAULT 1, ClassType TEXT DEFAULT '',
            src_file TEXT DEFAULT '', EquipInfo_Status_key TEXT DEFAULT NULL,
            EquipInfo_Status_value TEXT DEFAULT NULL, EquipInfo_BaseStatusId TEXT DEFAULT NULL,
            EquipInfo_MaxDurability REAL DEFAULT 100.0, EquipInfo_EquipCategory TEXT DEFAULT 'WEAPON',
            EquipInfo_LimitLevel INTEGER DEFAULT 1);
          CREATE TABLE IF NOT EXISTS Skill(
            row_id INTEGER PRIMARY KEY, Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT,
            SkillDetailInfo_MinLevelToLearn INTEGER DEFAULT 1, SkillDetailInfo_LearnInterval INTEGER DEFAULT 1,
            SkillDetailInfo_MaxLevel INTEGER DEFAULT 10, SkillDetailInfo_LimitedLevel INTEGER DEFAULT 0,
            SkillDetailInfo_SpToLearn INTEGER DEFAULT 1, SkillDetailInfo_AutoLearnSkillLevel INTEGER DEFAULT 0,
            SkillType TEXT DEFAULT 'ACTIVE', IsCatalapisSkill TEXT DEFAULT 'false',
            UseEventOptionInPvp TEXT DEFAULT 'true');
          INSERT OR REPLACE INTO Skill(row_id,Id,OwnerClassType,UsableClassTypeList) VALUES
            (1,'BK_DEFAULT_RAGE','BERSERKER',''),
            (2,'BK_ACTIVE_SLASH','BERSERKER',''),
            (3,'BK_NO_OID_SKILL','BERSERKER',''),
            (4,'SD_DEFAULT_SLASH','SWORD_DEMON','');
          CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT PRIMARY KEY, enabled INT);
          CREATE TABLE IF NOT EXISTS character_skill(
            character_id INT, skill_id TEXT, level INT, source TEXT, slot_order INT,
            created_at TEXT, updated_at TEXT, PRIMARY KEY(character_id,skill_id));
          CREATE TABLE IF NOT EXISTS character_skill_growth_event(
            character_id INT, skill_id TEXT, old_level INT, new_level INT);
          CREATE TABLE IF NOT EXISTS EventOptionInfo(
            row_id INTEGER PRIMARY KEY, Id TEXT, _parent_table TEXT, _parent_row_id TEXT,
            SkillLevelRange TEXT, EventOptionIds TEXT);
          CREATE TABLE IF NOT EXISTS character_protocol_skill(
            oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, skill_id TEXT,
            catalapis_consume_count INTEGER DEFAULT 0, bonus_point INTEGER DEFAULT 0,
            bonus_cooldown REAL DEFAULT 0, overclock_point INTEGER DEFAULT 0,
            UNIQUE(character_id, skill_id));
          CREATE TABLE IF NOT EXISTS character_class_change(
            character_id INT NOT NULL, quest_id TEXT NOT NULL, old_class TEXT NOT NULL,
            new_class TEXT NOT NULL, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
            PRIMARY KEY(character_id,quest_id));
          CREATE TABLE IF NOT EXISTS promotion_default_skill(class_id TEXT NOT NULL, skill_id TEXT NOT NULL);
          CREATE TABLE IF NOT EXISTS promotion_default_quick_slot(
            class_id TEXT NOT NULL, slot INT NOT NULL, skill_id TEXT NOT NULL, PRIMARY KEY(class_id,slot));
          INSERT OR REPLACE INTO promotion_default_quick_slot VALUES('SWORD_DEMON',1,'SD_DEFAULT_SLASH');
          CREATE TABLE IF NOT EXISTS role_protocol_default(
            scope TEXT, field_path TEXT, value_type TEXT, value TEXT);
          CREATE TABLE IF NOT EXISTS character_protocol_value(
            scope TEXT, character_id INTEGER, field_path TEXT, value_type TEXT, value TEXT);
          CREATE TABLE IF NOT EXISTS character_protocol_identity(
            character_id INTEGER PRIMARY KEY, player_serial INTEGER NOT NULL UNIQUE,
            source TEXT NOT NULL DEFAULT 'test', created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP);
          CREATE TABLE IF NOT EXISTS character_protocol_customizing(
            character_id INTEGER NOT NULL, part_type TEXT NOT NULL, mesh_index INTEGER NOT NULL,
            color1_index INTEGER NOT NULL DEFAULT 0, color2_index INTEGER NOT NULL DEFAULT 0,
            color3_index INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, part_type));
          CREATE TABLE IF NOT EXISTS character_protocol_customizing_state(
            character_id INTEGER PRIMARY KEY, skin_index INTEGER DEFAULT 0);
          CREATE TABLE IF NOT EXISTS role_protocol_status_type(status_key TEXT PRIMARY KEY, status_type TEXT);
          INSERT OR REPLACE INTO role_protocol_status_type VALUES
            ('MaxHp','Int64'),('MaxMp','Int64'),('AttackPower','Float'),('AttackSpeed','Float');
          CREATE TABLE IF NOT EXISTS role_protocol_actor_status_default(
            status_key TEXT PRIMARY KEY, status_type TEXT, value TEXT);
          INSERT OR REPLACE INTO role_protocol_actor_status_default VALUES
            ('MaxHp','Int64','1000'),('MaxMp','Int64','500'),('AttackPower','Float','120.0');
          CREATE TABLE IF NOT EXISTS class_actor_status_default(
            class_id TEXT, status_key TEXT, status_type TEXT, value TEXT);
          CREATE TABLE IF NOT EXISTS role_protocol_equipment_group(tab_index INTEGER PRIMARY KEY, slot_count INTEGER);
          CREATE TABLE IF NOT EXISTS vip_scene_step_enum(tier TEXT PRIMARY KEY, wire_value INTEGER);
          INSERT OR REPLACE INTO vip_scene_step_enum VALUES('NONE',0),('BRONZE',1),('SILVER',2),('GOLD',3),('PLATINUM',4),('DIAMOND',5);
          CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, tier TEXT, sub INTEGER, min_point INTEGER);
          CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL);
          CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER DEFAULT 0, membership_expire TEXT);
          CREATE TABLE IF NOT EXISTS character_title_slot(character_id INTEGER, slot INTEGER, title_id TEXT, PRIMARY KEY(character_id,slot));
          CREATE TABLE IF NOT EXISTS character_quest_title(
            oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, title_id TEXT, source_quest TEXT, expire_at INTEGER DEFAULT 0);
          CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT);
          CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL, slot INTEGER NOT NULL, oid INTEGER NOT NULL, PRIMARY KEY(character_id,slot));
          CREATE TABLE IF NOT EXISTS p3_worn(character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL, instance INTEGER NOT NULL DEFAULT 0, visible INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(character_id,tab,slot));
          CREATE TABLE IF NOT EXISTS p3_dye(instance INTEGER NOT NULL, channel INTEGER NOT NULL, color INTEGER NOT NULL, PRIMARY KEY(instance,channel));
          CREATE TABLE IF NOT EXISTS p4_avatar_visibility(character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL, visible INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(character_id,tab,slot));
          CREATE TABLE IF NOT EXISTS p4_hidden_equipment(character_id INTEGER NOT NULL, selector INTEGER NOT NULL, hidden INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id,selector));
          CREATE TABLE IF NOT EXISTS tutorial_progress_marker(tutorial_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1);
          CREATE TABLE IF NOT EXISTS character_tutorial_state(character_id INTEGER NOT NULL, tutorial_id TEXT NOT NULL, PRIMARY KEY(character_id,tutorial_id));
          CREATE TABLE IF NOT EXISTS ui_tutorial_notice_policy(tutorial_id TEXT PRIMARY KEY, suppress_notice INTEGER NOT NULL DEFAULT 0);
          CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL);
          INSERT OR REPLACE INTO stage_combat_power_setting VALUES
            ('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),
            ('primary_step_bonus',0.03),('attack_factor',1.0),('critical_BaseProbability',1.0),
            ('critical_DeltaPerValueDiff',1.0),('critical_Min',0.0),('critical_Max',6.0);
          CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY, required_rating REAL NOT NULL);
          INSERT OR REPLACE INTO stage_combat_power_critical_requirement VALUES(1,100.0);
          CREATE TABLE IF NOT EXISTS p3_status_revision(character_id INTEGER PRIMARY KEY, revision INTEGER NOT NULL DEFAULT 0);
          CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER NOT NULL, status_key TEXT NOT NULL, value INTEGER NOT NULL, PRIMARY KEY(character_id,status_key));
          CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT);
          INSERT OR REPLACE INTO InventoryExtendLevelInfo VALUES(0,48,0,'GeneralInfo_CN.xml');
          CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0);
          CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL DEFAULT 70);
          INSERT OR REPLACE INTO fatigue_rule VALUES(1,70);
          CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0);
          CREATE TABLE IF NOT EXISTS account_secondary_password_state(account_id INTEGER PRIMARY KEY, is_configured INTEGER NOT NULL DEFAULT 0);
          CREATE TABLE IF NOT EXISTS account_dye_point(account_id INTEGER PRIMARY KEY, points INTEGER NOT NULL DEFAULT 0);
          CREATE TABLE IF NOT EXISTS vip_fatigue_rule(vip_step TEXT, step_level INTEGER, bonus INTEGER);
          CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER DEFAULT 0, updated_at TEXT);
          CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT NOT NULL);
          INSERT OR REPLACE INTO guild_rule VALUES('novice_leave_level','1','test'),('novice_join_level','99','test');
          CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY KEY, state TEXT NOT NULL, updated_at INTEGER NOT NULL);
          CREATE TABLE IF NOT EXISTS game_guild(
            id INTEGER PRIMARY KEY AUTOINCREMENT, guild_id TEXT NOT NULL UNIQUE, promotion TEXT NOT NULL DEFAULT '',
            master_character_id INTEGER, level INTEGER NOT NULL DEFAULT 1, capacity INTEGER NOT NULL,
            novice INTEGER NOT NULL DEFAULT 0, hidden INTEGER NOT NULL DEFAULT 0,
            notice_title TEXT NOT NULL DEFAULT '', notice_content TEXT NOT NULL DEFAULT '',
            notice_writer TEXT NOT NULL DEFAULT '', notice_time INTEGER NOT NULL DEFAULT 0,
            created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP);
          CREATE TABLE IF NOT EXISTS guild_member(
            character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, grade TEXT NOT NULL,
            memo TEXT NOT NULL DEFAULT '', title TEXT NOT NULL DEFAULT '',
            contribution INTEGER NOT NULL DEFAULT 0, coin INTEGER NOT NULL DEFAULT 0, joined_at INTEGER NOT NULL);
          CREATE TABLE IF NOT EXISTS p12_special_attack_session(
            character_id INTEGER PRIMARY KEY, state TEXT NOT NULL DEFAULT 'IDLE',
            target_serial INTEGER NOT NULL DEFAULT 0, gauge_value INTEGER NOT NULL DEFAULT 0,
            activated_at_ms INTEGER NOT NULL DEFAULT 0, expires_at_ms INTEGER NOT NULL DEFAULT 0,
            cooldown_until_ms INTEGER NOT NULL DEFAULT 0, trigger_count INTEGER NOT NULL DEFAULT 0,
            updated_at INTEGER NOT NULL DEFAULT 0);
          """;
      for (String sql : ddl.split(";")) {
        if (!sql.isBlank()) {
          st.execute(sql);
        }
      }
      st.execute("ALTER TABLE game_character ADD COLUMN revive_stone INTEGER DEFAULT 0");
      st.execute("ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER DEFAULT 0");
      st.execute("ALTER TABLE game_character ADD COLUMN revive_stone_pccafe INTEGER DEFAULT 0");
      st.execute("ALTER TABLE game_character ADD COLUMN daily_time TEXT");
      st.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      List<Integer> eqSlots = RoleProtocolDefaults.equipmentGroupSlots();
      for (int i = 0; i < eqSlots.size(); i++) {
        st.execute("INSERT OR REPLACE INTO role_protocol_equipment_group VALUES(" + i + "," + eqSlots.get(i) + ")");
      }
      org.jfzr.data.dao.GuildDao.ensureLifecycleSchema(conn);
    }
  }

  private static ServerConfig buildConfig(Path dbPath, Path resDir) {
    ServerConfig base = ServerConfig.load();
    return new ServerConfig(
        base.bindAddress(), base.worldStatusPort(), base.gatewayPort(), base.gamePort(),
        dbPath.toString(), resDir.toAbsolutePath().toString(), base.frameMode(),
        base.frameDumpLimit(), base.worldName(), base.worldStatusText(), base.advertiseHost(),
        base.logLevel(), base.worldStatusReplyEnabled(), base.worldStatusReplyOp(),
        base.handshakeReplyEnabled(), base.loginBatchReplayEnabled(), base.loginBatchReplyIndices(),
        base.autoAdvanceEnabled(), base.autoAdvanceSec(), base.roleListFrom(), base.roleListTo(),
        base.keepAliveSec(), base.keepAliveEnabled(), base.worldStatusPushHex(), base.soloBalance());
  }

  private static GameContext createGameContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    List<Packet> frames = new ArrayList<>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int opcode = data.readUnsignedShortLE();
        check(length == data.readableBytes() + 6, "帧长度与载荷不匹配");
        byte[] body = new byte[length - 6];
        data.readBytes(body);
        frames.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return frames;
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static int countRows(Database db, String sql, long param) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    assertions++;
  }
}
