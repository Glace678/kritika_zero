/* 【模块职责】离线契约回归测试：验证 town.classChange 场景策略、WaveRouter context==null fail-closed、函数式 AOI 注入与单 WriteTxn 无死锁无双重扣券编排。
 * 【上游入口与下游输出】独立运行于临时 SQLite 与 EmbeddedChannel，覆盖 L003ClassChangeEndpoint、SceneOwnership、UnifiedOpcodeDispatcher、L003PostCommitSync 与 L003SkillMigrationEngine。
 * 【线程模型与不变量】单线程隔离临时库运行；每次修改静态绑定（DefaultService/AoiHooks）均在 finally 中还原，测试结束关闭批量写引擎并清理临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L003 路由名、门面防护、AOI 回调或单事务编排契约后必须运行本测试与 L003ProtocolCodecTest。
 */

package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.SkillActionsMigration;
import org.jfzr.expansion.l003.L003CharacterLockTable;
import org.jfzr.expansion.l003.L003ClassChangeAuthenticator;
import org.jfzr.expansion.l003.L003ClassChangeCodec;
import org.jfzr.expansion.l003.L003ClassChangeEndpoint;
import org.jfzr.expansion.l003.L003ClassChangeService;
import org.jfzr.expansion.l003.L003EquipmentCompatibilityService;
import org.jfzr.expansion.l003.L003PostCommitSync;
import org.jfzr.expansion.l003.L003SafeZoneGate;
import org.jfzr.expansion.l003.L003SkillMigrationEngine;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.SceneOwnership;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L003WiringContractTest {
  private static int checks = 0;

  private L003WiringContractTest() {}

  public static void main(String[] args) throws Exception {
    verifyRouteNameAndSceneOwnershipContract();
    verifyWaveRouterNullContextFailClosed();
    verifyFunctionalAoiInjectionAndNullFallback();
    verifySingleWriteTxnCompositionNoDeadlockNoDoubleDebit();
    System.out.println("L003_WIRING_CONTRACT_OK checks=" + checks);
  }

  private static void verifyRouteNameAndSceneOwnershipContract() {
    check(
        "town.classChange".equals(L003ClassChangeEndpoint.ROUTE_NAME),
        "ROUTE_NAME 必须对齐 town.classChange");

    SceneOwnership.ScenePolicy policy =
        SceneOwnership.defaultPolicyForDomain(L003ClassChangeEndpoint.ROUTE_NAME, true, false);
    check(
        policy == SceneOwnership.ScenePolicy.TOWN_ONLY,
        "SceneOwnership.defaultPolicyForDomain 必须返回 TOWN_ONLY，实际=" + policy);
    check(
        policy != SceneOwnership.ScenePolicy.DENY_ALL,
        "ROUTE_NAME 严禁落入 DENY_ALL");

    UnifiedOpcodeDispatcher.Builder<Object> builder =
        new UnifiedOpcodeDispatcher.Builder<>(op -> false);
    builder.game(
        L003ClassChangeEndpoint.ROUTE_NAME,
        (h, s, p) -> {},
        L003ClassChangeCodec.OP_C2S_FORMULA,
        L003ClassChangeCodec.OP_C2S_BINARY);
    UnifiedOpcodeDispatcher<Object> dispatcher =
        builder.freeze(
            op -> false,
            new UnifiedOpcodeDispatcher.Target<>(
                "binary", UnifiedOpcodeDispatcher.Preparation.SESSION, (h, s, p) -> {}),
            new UnifiedOpcodeDispatcher.Target<>(
                "unregistered", UnifiedOpcodeDispatcher.Preparation.UNREGISTERED, (h, s, p) -> {}));

    Session townSession = buildPhaseSession("town", "acc_town", Stage.GAME, 101, true, null, false);
    Session dungeonSession =
        buildPhaseSession("dungeon", "acc_dungeon", Stage.GAME, 101, false, "run-1", false);
    Session loadingSession =
        buildPhaseSession("loading", "acc_loading", Stage.GAME, 101, true, null, true);
    Session lobbySession = buildPhaseSession("lobby", "acc_lobby", Stage.GAME, 0, false, null, false);
    Session preAuthSession = buildPhaseSession("preauth", null, Stage.GATEWAY, 0, false, null, false);
    check(SceneOwnership.resolvePhase(townSession) == SceneOwnership.ScenePhase.TOWN, "townSession=TOWN");
    check(SceneOwnership.resolvePhase(dungeonSession) == SceneOwnership.ScenePhase.DUNGEON, "dungeonSession=DUNGEON");
    check(SceneOwnership.resolvePhase(loadingSession) == SceneOwnership.ScenePhase.LOADING, "loadingSession=LOADING");
    check(SceneOwnership.resolvePhase(lobbySession) == SceneOwnership.ScenePhase.LOBBY, "lobbySession=LOBBY");
    check(SceneOwnership.resolvePhase(preAuthSession) == SceneOwnership.ScenePhase.PRE_AUTH, "preAuthSession=PRE_AUTH");

    int[] ops = {L003ClassChangeCodec.OP_C2S_FORMULA, L003ClassChangeCodec.OP_C2S_BINARY};
    boolean[][] modes = {{false, false}, {true, false}, {true, true}};
    for (int op : ops) {
      for (boolean[] mode : modes) {
        UnifiedOpcodeDispatcher.Target<Object> target = dispatcher.resolve(op, mode[0], mode[1]);
        check(target != null, "已注册 opcode 必须解析出非空 Target: 0x" + Integer.toHexString(op));
        check(
            L003ClassChangeEndpoint.ROUTE_NAME.equals(target.name()),
            "Target.name 必须为 town.classChange");
        check(
            target.scenePolicy() == SceneOwnership.ScenePolicy.TOWN_ONLY,
            "Target.scenePolicy 必须为 TOWN_ONLY: 0x" + Integer.toHexString(op));
        check(SceneOwnership.allows(townSession, target), "TOWN 阶段必须允许转职请求");
        check(!SceneOwnership.allows(dungeonSession, target), "DUNGEON 阶段必须拒绝转职请求");
        check(!SceneOwnership.allows(loadingSession, target), "LOADING 阶段必须拒绝转职请求");
        check(!SceneOwnership.allows(lobbySession, target), "LOBBY 阶段必须拒绝转职请求");
        check(!SceneOwnership.allows(preAuthSession, target), "PRE_AUTH 阶段必须拒绝转职请求");
      }
    }
  }

  private static Session buildPhaseSession(
      String id,
      String account,
      Stage stage,
      int characterId,
      boolean villageEntry,
      String dungeonRunId,
      boolean loadingOpen) {
    Session session = new Session("sess-" + id, null, stage);
    if (account != null) {
      session.account(account);
    }
    if (characterId > 0) {
      session.characterId(characterId);
    }
    session.villageEntry(villageEntry);
    if (dungeonRunId != null) {
      session.dungeonRunId(dungeonRunId);
    }
    if (loadingOpen) {
      session.gate().open("portal-loading");
    }
    return session;
  }

  @SuppressWarnings("deprecation")
  private static void verifyWaveRouterNullContextFailClosed() {
    AtomicInteger serviceCalls = new AtomicInteger();
    L003ClassChangeService mockCommittedService =
        (ctx, sess, req) -> {
          serviceCalls.incrementAndGet();
          return L003ClassChangeService.ExecutionResult.committedSuccess();
        };

    Session validSession = new Session("sess-wave-null", null, Stage.GAME);
    validSession.characterId(42);
    Packet pktA970 = L003ClassChangeCodec.encodeC2sV1(0xA970, 0, 1, "DOOMBLADE");
    Packet pkt259A = L003ClassChangeCodec.encodeC2sV1(0x259A, 0, 1, "DOOMBLADE");

    L003ClassChangeEndpoint.bindDefaultService(mockCommittedService);
    try {
      List<Packet> replies = new ArrayList<>();
      boolean handledA970 =
          L003ClassChangeEndpoint.tryHandleFromWaveRouter(null, validSession, pktA970, replies::add);
      check(handledA970, "0xA970 在 context==null 时必须被拦截并 fail-closed");
      check(replies.size() == 1, "context==null 必须返回 1 个确定性回包");
      check(replies.get(0).opcode() == 0x3768, "0xA970 必须回复 0x3768");
      check(
          L003ClassChangeCodec.decodeResult(replies.get(0))
              == L003ClassChangeCodec.ERR_SERVICE_UNAVAILABLE,
          "context==null 必须返回 ERR_SERVICE_UNAVAILABLE (7)");

      replies.clear();
      boolean handled259A =
          L003ClassChangeEndpoint.tryHandleFromWaveRouter(null, validSession, pkt259A, replies::add);
      check(handled259A, "0x259A 在 context==null 时必须被拦截并 fail-closed");
      check(replies.size() == 1 && replies.get(0).opcode() == 0x2724, "0x259A 必须回复 0x2724");
      check(
          L003ClassChangeCodec.decodeResult(replies.get(0))
              == L003ClassChangeCodec.ERR_SERVICE_UNAVAILABLE,
          "0x259A context==null 必须返回 ERR_SERVICE_UNAVAILABLE (7)");
      check(serviceCalls.get() == 0, "context==null 绝不可透传调用 L003ClassChangeService.execute");
    } finally {
      L003ClassChangeEndpoint.bindDefaultService(null);
    }
  }

  private static void verifyFunctionalAoiInjectionAndNullFallback() throws Exception {
    Path tempDir = Files.createTempDirectory("l003-wiring-aoi-");
    Path dbPath = tempDir.resolve("aoi.sqlite");
    Path resDir =
        Files.isDirectory(Path.of("resource-minimal"))
            ? Path.of("resource-minimal")
            : Path.of("../resource-minimal");
    ServerConfig config = buildConfig(dbPath, resDir);

    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      seedPostCommitCatalog(db);
      try (GameContext ctx = createGameContext(config, db)) {
        long acc1 = ctx.accounts().findOrCreate("acc_actor", "").id();
        long acc2 = ctx.accounts().findOrCreate("acc_peer", "").id();
        var actorChar = ctx.characters().create(acc1, 0, "ActorOne", 12);
        var peerChar = ctx.characters().create(acc2, 0, "PeerTwo", 11);
        int actorCid = Math.toIntExact(actorChar.id());
        int peerCid = Math.toIntExact(peerChar.id());

        EmbeddedChannel actorCh = new EmbeddedChannel();
        EmbeddedChannel peerCh = new EmbeddedChannel();
        try {
          Session actor =
              buildTownSession(actorCh, "actor", "acc_actor", actorCid, 5001, 10f, 20f);
          Session peer = buildTownSession(peerCh, "peer", "acc_peer", peerCid, 5002, 12f, 22f);
          ctx.sessions().add(actor);
          ctx.sessions().add(peer);

          SpatialAoiGrid.Scenes aoi = new SpatialAoiGrid.Scenes();
          aoi.update(actor);
          aoi.update(peer);
          VillagePositionStream positionStream =
              new VillagePositionStream(ctx.sessions(), ctx::sendPacket, System::nanoTime, 10.0);

          // 1. Endpoint bindAoiHooks + non-null Supplier injection
          L003ClassChangeEndpoint.bindAoiHooks(() -> aoi, () -> positionStream);
          check(L003ClassChangeEndpoint.resolveAoi() == aoi, "bindAoiHooks 应返回绑定的 AOI 实例");
          check(
              L003ClassChangeEndpoint.resolveVillagePositions() == positionStream,
              "bindAoiHooks 应返回绑定的 VillagePositionStream 实例");

          L003PostCommitSync.SyncRequest req =
              new L003PostCommitSync.SyncRequest(
                  "GLADIBERSERKER",
                  "DOOMBLADE",
                  10,
                  20,
                  List.of(),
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

          L003PostCommitSync.SyncResult withAoi =
              L003PostCommitSync.afterCommit(
                  ctx,
                  actor,
                  req,
                  L003ClassChangeEndpoint.aoiSupplier(),
                  L003ClassChangeEndpoint.villagePositionsSupplier());
          check(withAoi.aoiNotifiedPeers() == 1, "函数式 AOI 注入应通知 1 个同城镇 peer");
          check(withAoi.aoiFailedPeers() == 0, "函数式 AOI 注入失败 peer 应为 0");
          List<Packet> peerFramesWithAoi = drain(peerCh);
          check(
              peerFramesWithAoi.size() == 3
                  && peerFramesWithAoi.get(0).opcode() == L003PostCommitSync.OP_DESTROY_ACTORS
                  && peerFramesWithAoi.get(2).opcode() == L003PostCommitSync.OP_POSITION_SYNC,
              "同城镇 peer 应收到 0xF7C0 -> otherPlayer -> 0x0F20 三帧");
          drain(actorCh);

          // 2. aoi == null & villagePositions == null fallback (simulating -Djfzr.p9.aoi=false)
          L003ClassChangeEndpoint.bindAoiHooks(() -> null, () -> null);
          check(L003ClassChangeEndpoint.resolveAoi() == null, "降级模式下 resolveAoi 应为 null");
          check(
              L003ClassChangeEndpoint.resolveVillagePositions() == null,
              "降级模式下 resolveVillagePositions 应为 null");

          L003PostCommitSync.SyncResult nullFallback =
              L003PostCommitSync.afterCommit(
                  ctx,
                  actor,
                  req,
                  L003ClassChangeEndpoint.aoiSupplier(),
                  L003ClassChangeEndpoint.villagePositionsSupplier());
          check(
              nullFallback.aoiNotifiedPeers() == 1 && nullFallback.aoiFailedPeers() == 0,
              "aoi=null & villagePositions=null 时应安全回退至 sessions.byStage(Stage.GAME)");
          List<Packet> peerFramesFallback = drain(peerCh);
          check(
              peerFramesFallback.size() == 3
                  && peerFramesFallback.get(0).opcode() == L003PostCommitSync.OP_DESTROY_ACTORS
                  && peerFramesFallback.get(2).opcode() == L003PostCommitSync.OP_POSITION_SYNC,
              "aoi=null 降级模式下 peer 仍应收到完整三帧");
        } finally {
          L003ClassChangeEndpoint.bindAoiHooks(null, null);
          actorCh.finishAndReleaseAll();
          peerCh.finishAndReleaseAll();
        }
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifySingleWriteTxnCompositionNoDeadlockNoDoubleDebit() throws Exception {
    Path tempDir = Files.createTempDirectory("l003-wiring-txn-");
    Path dbPath = tempDir.resolve("txn.sqlite");
    long charId = 701L;

    try (Database db = new Database(dbPath.toString())) {
      seedSingleTxnDatabase(db, charId);

      EmbeddedChannel ch = new EmbeddedChannel();
      try {
        Session safeSession = new Session("sess-safe-701", ch, Stage.GAME);
        safeSession.characterId((int) charId);
        safeSession.villageEntry(true);
        safeSession.combatPlayerHp(1000.0);

        L003SafeZoneGate gate = new L003SafeZoneGate((cid, name) -> false);
        L003SkillMigrationEngine engine =
            new L003SkillMigrationEngine(db, new L003CharacterLockTable(), 0L);

        record TxOutcome(
            L003ClassChangeAuthenticator.AuthorizationReceipt auth,
            L003EquipmentCompatibilityService.UnequipResult unequip,
            L003SkillMigrationEngine.Result migrated) {}

        L003SafeZoneGate.GuardedOutcome<TxOutcome> guarded =
            gate.executeGuarded(
                db,
                safeSession,
                (int) charId,
                "HeroContract",
                txConn -> {
                  var auth =
                      L003ClassChangeAuthenticator.authenticateAndConsumeInTx(
                          txConn,
                          new L003ClassChangeAuthenticator.Request(
                              charId, 0, 2, 9001L, "DOOMBLADE"));
                  var lineage = auth.lineage();
                  L003EquipmentCompatibilityService.UnequipResult unequip;
                  try {
                    unequip =
                        L003EquipmentCompatibilityService.unequipIncompatibleInTxn(
                            txConn, charId, lineage.nextClassType());
                  } catch (RuntimeException | java.sql.SQLException ex) {
                    throw ex;
                  } catch (Exception ex) {
                    throw new IllegalStateException(ex);
                  }
                  var migrated =
                      engine.migrateInTxn(
                          txConn,
                          new L003SkillMigrationEngine.Request(
                              charId,
                              lineage.oldClassType(),
                              lineage.nextClassType(),
                              null,
                              "voucher-contract-uid-1"));
                  return new TxOutcome(auth, unequip, migrated);
                });

        check(guarded.committed(), "单 WriteTxn 组合链路必须无 SQLITE_BUSY 死锁并成功提交");
        TxOutcome value = guarded.value();
        check(value != null, "提交结果不可为空");
        check(
            "GLADIBERSERKER".equals(value.auth().lineage().oldClassId())
                && "DOOMBLADE".equals(value.auth().lineage().nextClassId()),
            "LineageDecision 字符串职业代码必须匹配 GLADIBERSERKER -> DOOMBLADE");
        check(
            value.auth().lineage().oldClassType() == 11
                && value.auth().lineage().nextClassType() == 12,
            "LineageDecision 数值职业类型必须匹配 11 -> 12");
        check(
            value.migrated().oldClassCode().equals(value.auth().lineage().oldClassId())
                && value.migrated().newClassCode().equals(value.auth().lineage().nextClassId()),
            "技能迁移结果职业代码必须与 LineageDecision 完全一致");

        // Verify exact single voucher debit (initial stack_count=2 -> 1, no double debit)
        int remainingVoucherStack =
            readInt(db, "SELECT stack_count FROM character_inventory WHERE id=9001");
        check(remainingVoucherStack == 1, "转职券必须仅扣减 1 次（2 -> 1），实际=" + remainingVoucherStack);

        // Verify class_id updated and incompatible weapon unequipped into valid slot
        check(
            readInt(db, "SELECT class_id FROM game_character WHERE id=" + charId) == 12,
            "game_character.class_id 必须更新为 12 (DOOMBLADE)");
        check(
            value.unequip().unequippedItems().size() == 1,
            "不兼容旧武器应原子卸回 1 件，实际=" + value.unequip().unequippedItems().size());
        check(
            readInt(db, "SELECT COUNT(*) FROM character_equipment WHERE character_id=" + charId)
                == 0,
            "character_equipment 中旧职业武器应已移除");
        check(
            readInt(db, "SELECT equipped FROM character_inventory WHERE id=9002") == 0
                && readInt(db, "SELECT slot_index FROM character_inventory WHERE id=9002") >= 0,
            "卸回装备在 character_inventory 中必须 equipped=0 且 slot_index>=0");

        // Verify SP refunded & change key recorded
        check(
            value.migrated().spRefunded() == 6 && value.migrated().spAfter() == 26,
            "SP 返还应为 20 + 6 = 26，实际=" + value.migrated().spAfter());
        check(
            readInt(
                    db,
                    "SELECT COUNT(*) FROM character_class_change WHERE character_id="
                        + charId
                        + " AND quest_id='l003:voucher:voucher-contract-uid-1'")
                == 1,
            "character_class_change 必须记录唯一幂等键");
        check(engine.lockTable().activeLockCount() == 0, "事务结束后角色并发锁必须归零");
      } finally {
        ch.finishAndReleaseAll();
      }
    } finally {
      deleteTree(tempDir);
    }
  }

  private static Session buildTownSession(
      EmbeddedChannel ch, String id, String account, int cid, int serial, float x, float z) {
    Session s = new Session("sess-" + id, ch, Stage.GAME);
    s.account(account);
    s.characterId(cid);
    s.playerSerial(serial);
    s.villageEntry(true);
    s.identityFrameSent(true);
    s.currentStage("TOWN_MAIN");
    s.combatSector("SECTOR_0");
    s.scenePosition(new float[] {x, 0f, z});
    s.sceneDirection(new float[] {0f, 0f, 1f});
    s.sceneIdentity(
        new RoleBusinessFrames.Scene(
            serial, 1, 1, "player", x, 0f, z, 0f, 0f, 1f, 1f, 1f, 1f, 7, false, true));
    return s;
  }

  private static void seedPostCommitCatalog(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INTEGER, ActionListId TEXT, "
              + "Createable TEXT DEFAULT 'false', EquipCategories TEXT DEFAULT '', "
              + "StageDefaultActionId TEXT DEFAULT 'Stand', VillageDefaultActionId TEXT DEFAULT 'Stand', "
              + "DefaultCustomizing_SelectedSkinColorIndex INTEGER DEFAULT 0, "
              + "DefaultActionList TEXT DEFAULT 'WarriorActionList', DefaultAction TEXT DEFAULT 'Stand', "
              + "DefaultStage TEXT DEFAULT 'TOWN_MAIN', BaseStatusId TEXT DEFAULT '')");
      st.execute(
          "INSERT OR REPLACE INTO ClassInfo(row_id,Id,ClassType,ActionListId,Createable) VALUES "
              + "(11,'GLADIBERSERKER',11,'WARRIOR','false'),"
              + "(12,'DOOMBLADE',12,'WARRIOR','false')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS DefaultStatusData ("
              + "row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_equipment ("
              + "character_id INTEGER NOT NULL,slot TEXT NOT NULL,equip_id INTEGER NOT NULL,"
              + "source TEXT,note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP,"
              + "instance_id INTEGER,PRIMARY KEY(character_id,slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS item_detail ("
              + "equip_id INTEGER PRIMARY KEY,item_def_id TEXT NOT NULL,name_key TEXT,"
              + "name_cn TEXT,icon_path TEXT,mesh_path TEXT,item_level INTEGER,grade TEXT,"
              + "equip_category TEXT,equip_part TEXT,base_status_id TEXT,drop_model_category TEXT,"
              + "attack_power REAL,uid_lo INTEGER,uid_mid INTEGER,uid_hi INTEGER,src_file TEXT,"
              + "note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
              + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,"
              + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
              + "grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,"
              + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,"
              + "enhance_level INTEGER NOT NULL DEFAULT 0,"
              + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,"
              + "expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS item_status_by_level("
              + "level INTEGER PRIMARY KEY,attack_power REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS weapon_display_config("
              + "equip_id INTEGER PRIMARY KEY,panel_attack_power REAL NOT NULL,"
              + "source TEXT NOT NULL,updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_equipment_visibility("
              + "character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,hidden INTEGER NOT NULL DEFAULT 0,"
              + "PRIMARY KEY(character_id,slot_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, EquipPosition TEXT, InventoryTab TEXT, "
              + "Grade TEXT, LimitLevel INTEGER DEFAULT 1, ClassType TEXT DEFAULT '', "
              + "src_file TEXT DEFAULT '', EquipInfo_Status_key TEXT DEFAULT NULL, "
              + "EquipInfo_Status_value TEXT DEFAULT NULL, EquipInfo_BaseStatusId TEXT DEFAULT NULL, "
              + "EquipInfo_MaxDurability REAL DEFAULT 100.0, EquipInfo_EquipCategory TEXT DEFAULT 'WEAPON', "
              + "EquipInfo_LimitLevel INTEGER DEFAULT 1)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Skill ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT, "
              + "SkillDetailInfo_MinLevelToLearn INTEGER DEFAULT 1, "
              + "SkillDetailInfo_MaxLevel INTEGER DEFAULT 10, SkillType TEXT DEFAULT 'ACTIVE', "
              + "IsCatalapisSkill TEXT DEFAULT 'false', UseEventOptionInPvp TEXT DEFAULT 'true')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS EventOptionInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, _parent_table TEXT, _parent_row_id TEXT, "
              + "SkillLevelRange TEXT, EventOptionIds TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_protocol_skill ("
              + "oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, skill_id TEXT, "
              + "catalapis_consume_count INTEGER DEFAULT 0, bonus_point INTEGER DEFAULT 0, "
              + "bonus_cooldown REAL DEFAULT 0, overclock_point INTEGER DEFAULT 0, "
              + "UNIQUE(character_id, skill_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_skill_event ("
              + "serial INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "skill_id TEXT NOT NULL, event_id TEXT NOT NULL, UNIQUE(character_id,skill_id,event_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS role_protocol_default ("
              + "scope TEXT, field_path TEXT, value_type TEXT, value TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_protocol_value ("
              + "scope TEXT, character_id INTEGER, field_path TEXT, value_type TEXT, value TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_protocol_identity ("
              + "character_id INTEGER PRIMARY KEY, player_serial INTEGER NOT NULL UNIQUE, "
              + "source TEXT NOT NULL DEFAULT 'test', created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_protocol_customizing ("
              + "character_id INTEGER NOT NULL, part_type TEXT NOT NULL, mesh_index INTEGER NOT NULL, "
              + "color1_index INTEGER NOT NULL DEFAULT 0, color2_index INTEGER NOT NULL DEFAULT 0, "
              + "color3_index INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, part_type))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_protocol_customizing_state ("
              + "character_id INTEGER PRIMARY KEY, skin_index INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS role_protocol_status_type ("
              + "status_key TEXT PRIMARY KEY, status_type TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO role_protocol_status_type VALUES "
              + "('MaxHp','Int64'),('MaxMp','Int64'),('AttackPower','Float')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS role_protocol_actor_status_default ("
              + "status_key TEXT PRIMARY KEY, status_type TEXT, value TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO role_protocol_actor_status_default VALUES "
              + "('MaxHp','Int64','1000'),('MaxMp','Int64','500'),('AttackPower','Float','120.0')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS class_actor_status_default ("
              + "class_id TEXT, status_key TEXT, status_type TEXT, value TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS role_protocol_equipment_group ("
              + "tab_index INTEGER PRIMARY KEY, slot_count INTEGER)");
      List<Integer> eqSlots = RoleProtocolDefaults.equipmentGroupSlots();
      for (int i = 0; i < eqSlots.size(); i++) {
        st.execute(
            "INSERT OR REPLACE INTO role_protocol_equipment_group VALUES ("
                + i
                + ","
                + eqSlots.get(i)
                + ")");
      }
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_scene_step_enum (tier TEXT PRIMARY KEY, wire_value INTEGER)");
      st.execute(
          "INSERT OR REPLACE INTO vip_scene_step_enum VALUES "
              + "('NONE',0),('BRONZE',1),('SILVER',2),('GOLD',3),('PLATINUM',4),('DIAMOND',5)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_level_rule ("
              + "level INTEGER PRIMARY KEY, tier TEXT, sub INTEGER, min_point INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_effect_status ("
              + "vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_vip ("
              + "account_id INTEGER PRIMARY KEY, vip_point INTEGER DEFAULT 0, membership_expire TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_title_slot ("
              + "character_id INTEGER, slot INTEGER, title_id TEXT, PRIMARY KEY(character_id, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_title ("
              + "oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, title_id TEXT, "
              + "source_quest TEXT, expire_at INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_title_definition ("
              + "title_id TEXT PRIMARY KEY, definition_xml TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_selected_title ("
              + "character_id INTEGER NOT NULL, slot INTEGER NOT NULL, oid INTEGER NOT NULL, "
              + "PRIMARY KEY(character_id, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_worn ("
              + "character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL, "
              + "instance INTEGER NOT NULL DEFAULT 0, visible INTEGER NOT NULL DEFAULT 1, "
              + "PRIMARY KEY(character_id, tab, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_dye ("
              + "instance INTEGER NOT NULL, channel INTEGER NOT NULL, color INTEGER NOT NULL, "
              + "PRIMARY KEY(instance, channel))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_avatar_visibility ("
              + "character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL, "
              + "visible INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(character_id, tab, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_hidden_equipment ("
              + "character_id INTEGER NOT NULL, selector INTEGER NOT NULL, "
              + "hidden INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, selector))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS tutorial_progress_marker ("
              + "tutorial_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_tutorial_state ("
              + "character_id INTEGER NOT NULL, tutorial_id TEXT NOT NULL, "
              + "PRIMARY KEY(character_id, tutorial_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ui_tutorial_notice_policy ("
              + "tutorial_id TEXT PRIMARY KEY, suppress_notice INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_combat_power_setting ("
              + "key TEXT PRIMARY KEY, value REAL NOT NULL)");
      st.execute(
          "INSERT OR REPLACE INTO stage_combat_power_setting VALUES "
              + "('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),"
              + "('primary_step_bonus',0.03),('attack_factor',1.0),('critical_BaseProbability',1.0),"
              + "('critical_DeltaPerValueDiff',1.0),('critical_Min',0.0),('critical_Max',6.0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement ("
              + "level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)");
      st.execute("INSERT OR REPLACE INTO stage_combat_power_critical_requirement VALUES (1, 100.0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_status_revision ("
              + "character_id INTEGER PRIMARY KEY, revision INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_item_quick_slot ("
              + "character_id INTEGER NOT NULL, skill_tab INTEGER NOT NULL DEFAULT 0, "
              + "slot INTEGER NOT NULL, item_id TEXT NOT NULL, PRIMARY KEY(character_id,skill_tab,slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat ("
              + "character_id INTEGER NOT NULL, status_key TEXT NOT NULL, value INTEGER NOT NULL, "
              + "PRIMARY KEY(character_id, status_key))");
      st.execute("ALTER TABLE game_character ADD COLUMN revive_stone INTEGER DEFAULT 0");
      st.execute("ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER DEFAULT 0");
      st.execute("ALTER TABLE game_character ADD COLUMN revive_stone_pccafe INTEGER DEFAULT 0");
      st.execute("ALTER TABLE game_character ADD COLUMN daily_time TEXT");
      st.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo ("
              + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO InventoryExtendLevelInfo VALUES (0, 48, 0, 'GeneralInfo_CN.xml')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion ("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS fatigue_rule ("
              + "id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL DEFAULT 70)");
      st.execute("INSERT OR REPLACE INTO fatigue_rule VALUES (1, 70)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_fatigue ("
              + "character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, "
              + "base_spent INTEGER NOT NULL DEFAULT 0, "
              + "membership_spent INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_secondary_password_state ("
              + "account_id INTEGER PRIMARY KEY, is_configured INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_dye_point ("
              + "account_id INTEGER PRIMARY KEY, points INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_fatigue_rule ("
              + "vip_step TEXT, step_level INTEGER, bonus INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_progression ("
              + "character_id INTEGER PRIMARY KEY, "
              + "skill_points INTEGER DEFAULT 0, updated_at TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL)");
      st.execute(
          "INSERT OR REPLACE INTO guild_rule VALUES "
              + "('novice_leave_level','1','test'),('novice_join_level','99','test')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_novice_guild("
              + "character_id INTEGER PRIMARY KEY,state TEXT NOT NULL,updated_at INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_guild("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,guild_id TEXT NOT NULL UNIQUE,"
              + "promotion TEXT NOT NULL DEFAULT '',master_character_id INTEGER,"
              + "level INTEGER NOT NULL DEFAULT 1,capacity INTEGER NOT NULL,"
              + "novice INTEGER NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,"
              + "notice_title TEXT NOT NULL DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',"
              + "notice_writer TEXT NOT NULL DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0,"
              + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_member("
              + "character_id INTEGER PRIMARY KEY,guild_id INTEGER NOT NULL,"
              + "grade TEXT NOT NULL,memo TEXT NOT NULL DEFAULT '',"
              + "title TEXT NOT NULL DEFAULT '',contribution INTEGER NOT NULL DEFAULT 0,"
              + "coin INTEGER NOT NULL DEFAULT 0,joined_at INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_special_attack_session("
              + "character_id INTEGER PRIMARY KEY,state TEXT NOT NULL DEFAULT 'IDLE',"
              + "target_serial INTEGER NOT NULL DEFAULT 0,gauge_value INTEGER NOT NULL DEFAULT 0,"
              + "activated_at_ms INTEGER NOT NULL DEFAULT 0,expires_at_ms INTEGER NOT NULL DEFAULT 0,"
              + "cooldown_until_ms INTEGER NOT NULL DEFAULT 0,trigger_count INTEGER NOT NULL DEFAULT 0,"
              + "updated_at INTEGER NOT NULL DEFAULT 0)");
    }
  }

  private static void seedSingleTxnDatabase(Database db, long charId) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      String ddl =
          """
          CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INT,exp INT DEFAULT 0,class_id INT,updated_at TEXT);
          CREATE TABLE character_progression(character_id INTEGER PRIMARY KEY,skill_points INT,updated_at TEXT);
          CREATE TABLE ClassInfo(row_id INT,Id TEXT,ClassType TEXT,ActionListId TEXT,IsCreateableClass TEXT,EquipCategories TEXT,DefaultSkills TEXT,InitialSkills TEXT);
          CREATE TABLE Skill(row_id INT,Id TEXT,OwnerClassType TEXT,UsableClassTypeList TEXT,SkillDetailInfo_MaxLevel INT,
            SkillDetailInfo_MinLevelToLearn INT,SkillDetailInfo_LearnInterval INT,SkillDetailInfo_LimitedLevel INT,
            SkillDetailInfo_SpToLearn INT,IncompatibleSkills TEXT,BeAwakenToLearn TEXT,IsAwakeningSkill TEXT,
            IsDeadlySkill TEXT,IsOvercome TEXT,SkillDetailInfo_AwakeningPointToLearn INT,SkillDetailInfo_TierAttackPowerToLearn INT,
            IsCatalapisSkill TEXT,UseEventOptionInPvp TEXT,SkillDetailInfo_AutoLearnSkillLevel INT,SkillType TEXT);
          CREATE TABLE EventOptionInfo(row_id INT,_parent_table TEXT,_parent_row_id TEXT,SkillLevelRange TEXT,EventOptionIds TEXT,Id TEXT);
          CREATE TABLE skill_level_growth_rule(skill_id TEXT PRIMARY KEY,enabled INT);
          CREATE TABLE character_skill(character_id INT,skill_id TEXT,level INT,source TEXT,slot_order INT,
            created_at TEXT,updated_at TEXT,PRIMARY KEY(character_id,skill_id));
          CREATE TABLE character_skill_growth_event(character_id INT,skill_id TEXT,old_level INT,new_level INT);
          CREATE TABLE character_protocol_skill(oid INTEGER PRIMARY KEY AUTOINCREMENT,character_id INT,skill_id TEXT,
            bonus_point INT DEFAULT 0,bonus_cooldown REAL DEFAULT 0,catalapis_consume_count INT DEFAULT 0,
            overclock_point INT DEFAULT 0,UNIQUE(character_id,skill_id));
          CREATE TABLE character_class_change(character_id INT NOT NULL,quest_id TEXT NOT NULL,old_class TEXT NOT NULL,
            new_class TEXT NOT NULL,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,PRIMARY KEY(character_id,quest_id));
          CREATE TABLE promotion_default_skill(class_id TEXT NOT NULL,skill_id TEXT NOT NULL);
          CREATE TABLE promotion_default_quick_slot(class_id TEXT NOT NULL,slot INT NOT NULL,skill_id TEXT NOT NULL,PRIMARY KEY(class_id,slot));
          CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INT,item_row_id INT,item_id TEXT,
            stack_count INT,option_choice TEXT,expire_time TEXT,tab INT,slot_index INT,slot_key INT,equipped INT);
          CREATE TABLE character_equipment(character_id INT NOT NULL,slot TEXT NOT NULL,equip_id INT NOT NULL DEFAULT 0,
            instance_id INT,PRIMARY KEY(character_id,slot));
          CREATE TABLE p3_worn(character_id INT NOT NULL,tab INT NOT NULL,slot INT NOT NULL,
            instance INT NOT NULL DEFAULT 0,visible INT NOT NULL DEFAULT 1,PRIMARY KEY(character_id,tab,slot));
          CREATE TABLE equipment_slot_map(slot TEXT PRIMARY KEY,inventory_tab TEXT);
          CREATE TABLE inventory_tab_map(tab_value INT,code TEXT,scope TEXT);
          CREATE TABLE character_inventory_expansion(character_id INT PRIMARY KEY,paid_expand_level INT DEFAULT 0);
          CREATE TABLE InventoryExtendLevelInfo(src_file TEXT,ExpandLevel INT,SlotSize INT,CashInventoryNumber INT);
          CREATE TABLE ItemInfo(row_id INT,Id TEXT,InventoryTab TEXT,EquipInfo_EquipCategory TEXT,UsableInfo_UseEffect TEXT);
          """;
      for (String sql : ddl.split(";")) {
        if (!sql.isBlank()) {
          st.execute(sql);
        }
      }
    }
    SkillActionsMigration.apply(db);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO ClassInfo VALUES "
              + "(11,'GLADIBERSERKER','11','WARRIOR','false','GREAT_SWORD|PLATE','GB_DEFAULT','GB_INIT'),"
              + "(12,'DOOMBLADE','12','WARRIOR','false','KATANA|PLATE','DB_DEFAULT','DB_INIT')");
      st.execute(
          "INSERT INTO ItemInfo VALUES "
              + "(1,'CN_Ticket_ClassChange_Group_WA_01_Bind','CONSUMABLE_TAB','','CLASS_CHANGE'),"
              + "(2,'ITEM_GB_SWORD','EQUIPMENT_TAB','GREAT_SWORD','')");
      st.execute("INSERT INTO equipment_slot_map VALUES ('MAIN_WEAPON','EQUIPMENT_TAB')");
      st.execute(
          "INSERT INTO inventory_tab_map VALUES "
              + "(0,'CONSUMABLE_TAB','ROLE'),(1,'EQUIPMENT_TAB','ROLE'),(2,'AVATAR_TAB','AVATAR'),(3,'PET_TAB','PET')");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml',0,24,0)");
      st.execute(
          "INSERT INTO Skill VALUES "
              + "(1,'GB_ACTIVE','GLADIBERSERKER','',10,1,1,0,2,'','false','false','false','false',0,0,'false','false',0,'ACTIVE'),"
              + "(2,'DB_DEFAULT','DOOMBLADE','',10,1,1,0,2,'','false','false','false','false',0,0,'false','false',0,'ACTIVE'),"
              + "(3,'DB_INIT','DOOMBLADE','',5,1,1,0,1,'','false','false','false','false',0,0,'false','false',0,'PASSIVE')");
      st.execute(
          "INSERT INTO game_character VALUES ("
              + charId
              + ",60,0,11,'2026-01-01 00:00:00')");
      st.execute(
          "INSERT INTO character_progression VALUES ("
              + charId
              + ",20,'2026-01-01 00:00:00')");
      st.execute(
          "INSERT INTO character_inventory VALUES "
              + "(9001,"
              + charId
              + ",1,'CN_Ticket_ClassChange_Group_WA_01_Bind',2,'',NULL,0,2,2,0),"
              + "(9002,"
              + charId
              + ",2,'ITEM_GB_SWORD',1,'',NULL,1,-1,-1,1)");
      st.execute(
          "INSERT INTO character_equipment VALUES (" + charId + ",'MAIN_WEAPON',2001,9002)");
      st.execute(
          "INSERT INTO character_skill VALUES "
              + "("
              + charId
              + ",'GB_ACTIVE',3,'learned',1,'2026-01-01','2026-01-01'),"
              + "("
              + charId
              + ",'RoleSkill_Dash',1,'system',NULL,'2026-01-01','2026-01-01')");
      st.execute(
          "INSERT INTO character_skill_spending(character_id,skill_id,old_level,new_level,sp_cost) "
              + "VALUES ("
              + charId
              + ",'GB_ACTIVE',0,3,6)");
    }
  }

  private static ServerConfig buildConfig(Path dbPath, Path resDir) {
    ServerConfig base = ServerConfig.load();
    return new ServerConfig(
        base.bindAddress(),
        base.worldStatusPort(),
        base.gatewayPort(),
        base.gamePort(),
        dbPath.toString(),
        resDir.toAbsolutePath().toString(),
        base.frameMode(),
        base.frameDumpLimit(),
        base.worldName(),
        base.worldStatusText(),
        base.advertiseHost(),
        base.logLevel(),
        base.worldStatusReplyEnabled(),
        base.worldStatusReplyOp(),
        base.handshakeReplyEnabled(),
        base.loginBatchReplayEnabled(),
        base.loginBatchReplyIndices(),
        base.autoAdvanceEnabled(),
        base.autoAdvanceSec(),
        base.roleListFrom(),
        base.roleListTo(),
        base.keepAliveSec(),
        base.keepAliveEnabled(),
        base.worldStatusPushHex(),
        base.soloBalance());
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

  private static int readInt(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      check(rs.next(), "查询结果为空: " + sql);
      return rs.getInt(1);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream
          .sorted((a, b) -> b.compareTo(a))
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (Exception ignored) {
                }
              });
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    checks++;
  }
}
