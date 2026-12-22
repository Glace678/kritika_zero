// 【模块职责】技能输入、命中、战斗掉落与关卡结算。
// 【上游入口与下游输出】游戏会话分派器调用本域；使用原有消息、服务和存储接口。
// 【线程模型与不变量】按实际命中和原有前摇结算，不能读玩家按键预测。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改行为前用 ZenithDispatchRegression 与对应玩家场景核对。
package org.jfzr.handler;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import org.jfzr.balance.StageLedger;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.feature.DailyMissionSync;
import org.jfzr.game.GameContext;
import org.jfzr.game.MonsterExperienceSync;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.game.ReviveSync;
import org.jfzr.game.StageLicenseSync;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.session.Session;
import org.jfzr.util.Hex;
import static org.jfzr.handler.GameHandler.log;
import static org.jfzr.handler.OpcodeCatalog.*;

public final class CombatActionRouter {
  @FunctionalInterface
  public interface CombatReportListener {
    void onCombatUplink(GameContext context, Session session, Packet packet);
  }

  private static volatile CombatReportListener combatReportListener;

  public static void setCombatReportListener(CombatReportListener listener) {
    combatReportListener = listener;
  }

  public static CombatReportListener getCombatReportListener() {
    return combatReportListener;
  }

  public static void clearCombatReportListener() {
    combatReportListener = null;
  }

  static void register(UnifiedOpcodeDispatcher.Builder<GameHandler> index) {
    index.game("combat.report", CombatActionRouter::onCombatReport,
        OP_COMBAT_REPORT_04B1, OP_COMBAT_REPORT_2F74, OP_COMBAT_REPORT_493E, OP_COMBAT_REPORT_8FBC);
    index.game("combat.presentation", CombatActionRouter::onCombatRecordOnly, OP_CHANGE_STATUS, OP_START_STATUS_DELTA, OP_COMBAT_PRESENTATION_BF6A, OP_SKILL_ACTION_SYNC);
    index.game("combat.cast", CombatActionRouter::applySkillAndPublishMana, OP_USE_SKILL);
    index.game("combat.revive", (h, s, p) -> ReviveSync.handle(h.ctx, s, p.body()), OP_COMBAT_REVIVE);
    index.game("combat.contact", CombatActionRouter::onProjectileHit, OP_REQUEST_PROJECTILE_HIT);
  }

  private static void onCombatReport(GameHandler game, Session session, Packet packet) {
    org.jfzr.feature.P12CombatReports.handle(game.ctx, session, packet);
    forwardToReportListener(game.ctx, session, packet);
  }

  static void applySkillAndPublishMana(GameHandler game, Session clientSession, Packet packet) throws Exception {
    final byte[] payload;
    try {
      payload = org.jfzr.protocol.NativeRequestEnvelope.payload(packet, 18, 2048);
    } catch (IllegalArgumentException malformedFrame) {
      return;
    }
    if (clientSession.stageRoom().combat().useSkill(
        clientSession, payload, game.ctx.nativeLaunches(), game.ctx.skillBlessings(),
        change -> game.ctx.sendPacket(clientSession, change))) {
      game.ctx.sendPacket(
          clientSession,
          new Packet(
              8730,
              org.jfzr.protocol.StatusBundleCodec.build(
                  clientSession.playerSerial(),
                  java.util.Map.of("Mp", clientSession.combatPlayerMp()))));
      if (game.ctx.authoredPractice() != null) {
        clientSession.stageRoom().scheduleAuthoredPractice(game.ctx.authoredPractice());
      }
    }
  }

  static void onStageReward(GameHandler game, Session clientSession, Packet packet) {
    var tower = clientSession.stageRoom().combat().tower();
    if (tower != null) {
      tower.reserveServiceSlot(clientSession);
    }

    game.stageSettlement.claim(clientSession, packet.body());
    if (tower != null) {
      tower.publishService(game.ctx, clientSession);
    }
  }

  private record ClearCommitResult(
      boolean committed,
      boolean alreadyCleared,
      long goldBefore,
      long goldAfter,
      long expGranted,
      CharacterProgressionDao.Change progression,
      String difficulty) {}

  static void onStageClear(GameHandler game, Session clientSession, Packet packet) {
    byte[] currentBody = packet.body() == null ? new byte[0] : packet.body();
    log.info(
        "[Game] StageClear(0x3BBF) len={} body={}",
        currentBody.length,
        Hex.toHex(currentBody, 0, Math.min(currentBody.length, 60)));
    CharacterDao.Character character = charOf(game, clientSession);
    String stageId = clientSession.currentStage();
    if (character != null && !clientSession.villageEntry() && stageId != null && !stageId.isBlank()) {
      String runId = resolveClearRunId(clientSession, stageId);
      float clearTimeSec = readClearPlayTime(currentBody);
      String difficulty = resolveDifficultyName(game, clientSession.dungeonDifficulty());
      ClearCommitResult result =
          commitStageClear(game, character.id(), runId, stageId, difficulty, clearTimeSec, currentBody);
      if (result.committed()) {
        publishClearUpdates(game, clientSession, character, stageId, runId, difficulty, result);
      }
    }
    game.ctx.sendPacket(clientSession, new Packet(F_STAGE_CLEAR, currentBody));
    log.info("[Game] StageClear -> 0x2245 ack ({}B)", currentBody.length);
  }

  private static String resolveClearRunId(Session session, String stageId) {
    String existing = session.dungeonRunId();
    if (existing != null && !existing.isBlank()) {
      return existing;
    }
    long entry = session.stageRoom().combat().sectorEntryGeneration();
    String generated = "clear-" + stageId + "-" + entry + "-" + UUID.randomUUID().toString().substring(0, 8);
    session.dungeonRunId(generated);
    return generated;
  }

  private static float readClearPlayTime(byte[] body) {
    if (body == null || body.length < 4) {
      return 0.0F;
    }
    float value = ByteBuffer.wrap(body, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getFloat();
    return Float.isFinite(value) && value >= 0.0F ? value : 0.0F;
  }

  private static String resolveDifficultyName(GameHandler game, int wireValue) {
    try {
      String name = game.ctx.stageLicenses().difficulty(wireValue);
      return name == null || name.isBlank() ? "NORMAL" : name;
    } catch (RuntimeException ex) {
      log.warn("[Game] resolve difficulty {} failed: {}", wireValue, ex.getMessage());
      return "NORMAL";
    }
  }

  private static ClearCommitResult commitStageClear(
      GameHandler game, long charId, String runId, String stageId,
      String difficulty, float clearTimeSec, byte[] body) {
    try (Connection conn = game.ctx.database().open(); Statement stmt = conn.createStatement()) {
      stmt.execute("PRAGMA busy_timeout=5000");
      ensureClearCommitTable(stmt);
      stmt.execute("BEGIN IMMEDIATE");
      try {
        ClearCommitResult res = executeClearTxn(conn, charId, runId, stageId, difficulty, clearTimeSec, body);
        stmt.execute("COMMIT");
        return res;
      } catch (Exception ex) {
        stmt.execute("ROLLBACK");
        log.warn("[Game] StageClear commit rolled back char={} run={}: {}", charId, runId, ex.getMessage());
        return new ClearCommitResult(false, false, 0L, 0L, 0L, null, difficulty);
      }
    } catch (SQLException ex) {
      log.warn("[Game] StageClear DB error char={} run={}: {}", charId, runId, ex.getMessage());
      return new ClearCommitResult(false, false, 0L, 0L, 0L, null, difficulty);
    }
  }

  private static void ensureClearCommitTable(Statement stmt) throws SQLException {
    stmt.execute(
        "CREATE TABLE IF NOT EXISTS stage_clear_commit("
            + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL,"
            + "difficulty TEXT NOT NULL, clear_time_sec REAL NOT NULL, clear_exp INTEGER NOT NULL,"
            + "clear_gold INTEGER NOT NULL, body_hash TEXT NOT NULL,"
            + "committed_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,"
            + "PRIMARY KEY(character_id, run_id))");
  }

  private static ClearCommitResult executeClearTxn(
      Connection conn, long charId, String runId, String stageId,
      String difficulty, float clearTimeSec, byte[] body) throws Exception {
    if (rowExists(conn, "SELECT 1 FROM stage_clear_commit WHERE character_id=? AND run_id=?", charId, runId)) {
      return new ClearCommitResult(false, true, 0L, 0L, 0L, null, difficulty);
    }
    boolean settledByCard = alreadySettledByCard(conn, charId, runId);
    long[] rewards = settledByCard ? new long[] {0L, 0L} : readStageClearRewards(conn, stageId, difficulty);
    long expAward = rewards[0];
    long goldAward = rewards[1];
    long goldBefore = readCharacterGold(conn, charId);
    long goldAfter = goldAward > 0L ? applyCharacterGold(conn, charId, goldBefore, goldAward) : goldBefore;
    CharacterProgressionDao.Change prog = expAward > 0L ? grantClearExp(conn, charId, runId, expAward) : null;
    long appliedExp = prog != null && prog.applied() ? prog.amount() : 0L;
    insertClearCommit(conn, charId, runId, stageId, difficulty, clearTimeSec, appliedExp, goldAfter - goldBefore, body);
    return new ClearCommitResult(true, false, goldBefore, goldAfter, appliedExp, prog, difficulty);
  }

  private static void insertClearCommit(
      Connection conn, long charId, String runId, String stageId,
      String difficulty, float clearTimeSec, long exp, long gold, byte[] body) throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO stage_clear_commit"
            + "(character_id,run_id,stage_id,difficulty,clear_time_sec,clear_exp,clear_gold,body_hash)"
            + " VALUES(?,?,?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setString(2, runId);
      ps.setString(3, stageId);
      ps.setString(4, difficulty);
      ps.setFloat(5, clearTimeSec);
      ps.setLong(6, exp);
      ps.setLong(7, gold);
      ps.setString(8, sha256Short(body));
      ps.executeUpdate();
    }
  }

  private static boolean alreadySettledByCard(Connection conn, long charId, String runId) throws SQLException {
    if (tableExists(conn, "p3_stage_ledger")
        && rowExists(conn, "SELECT 1 FROM p3_stage_ledger WHERE character_id=? AND run_id=? LIMIT 1", charId, runId)) {
      return true;
    }
    return tableExists(conn, "stage_settlement_run")
        && rowExists(conn, "SELECT 1 FROM stage_settlement_run WHERE character_id=? AND run_id=? AND claimed_at IS NOT NULL LIMIT 1", charId, runId);
  }

  private static long[] readStageClearRewards(Connection conn, String stageId, String difficulty) throws SQLException {
    if (!tableExists(conn, "StageInfo")) {
      return new long[] {0L, 0L};
    }
    boolean hasDiff = tableExists(conn, "StageDifficultySettingInfo");
    String sql = hasDiff
        ? "SELECT COALESCE(s.ClearExp,0), COALESCE(s.ClearGold,0), d.StageClearBonus_ExpBonusRate, d.StageClearBonus_GoldBonusRate"
            + " FROM StageInfo s LEFT JOIN StageDifficultySettingInfo d ON d.Id=?"
            + " WHERE s.Id=? ORDER BY CASE s.StageType WHEN 'STAGE' THEN 0 ELSE 1 END, s.row_id LIMIT 1"
        : "SELECT COALESCE(ClearExp,0), COALESCE(ClearGold,0), '', '' FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (hasDiff) {
        ps.setString(1, difficulty);
        ps.setString(2, stageId);
      } else {
        ps.setString(1, stageId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new long[] {0L, 0L};
        }
        long baseExp = Math.max(0L, rs.getLong(1));
        long baseGold = Math.max(0L, rs.getLong(2));
        return new long[] {
          StageLedger.net(baseExp, rs.getString(3)),
          StageLedger.net(baseGold, rs.getString(4))
        };
      }
    }
  }

  private static long readCharacterGold(Connection conn, long charId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setLong(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long applyCharacterGold(Connection conn, long charId, long before, long delta) throws SQLException {
    long capped = delta > Long.MAX_VALUE - before ? Long.MAX_VALUE : before + delta;
    try (PreparedStatement ps = conn.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
      ps.setLong(1, capped);
      ps.setLong(2, charId);
      ps.executeUpdate();
    }
    return capped;
  }

  private static CharacterProgressionDao.Change grantClearExp(
      Connection conn, long charId, String runId, long expAward) {
    try {
      return CharacterProgressionDao.grant(conn, charId, "stage_clear:" + runId, expAward, "stage_clear");
    } catch (Exception ex) {
      log.warn("[Game] StageClear exp skipped char={} run={}: {}", charId, runId, ex.getMessage());
      return null;
    }
  }

  private static void publishClearUpdates(
      GameHandler game, Session session, CharacterDao.Character character,
      String stageId, String runId, String difficulty, ClearCommitResult result) {
    if (result.goldAfter() != result.goldBefore()) {
      game.ctx.sendRaw(
          session,
          new Packet(9317, ProgressionSync.playerInfo(character.name(), 3, result.goldAfter(), result.goldBefore(), 1)));
    }
    if (result.progression() != null && result.progression().applied() && result.progression().amount() > 0L) {
      ProgressionSync.publish(game.ctx, session, result.progression());
    }
    try {
      if (game.ctx.stageLicenses().recordClear(character.id(), runId, stageId, difficulty)) {
        StageLicenseSync.publish(game.ctx, session);
      }
    } catch (RuntimeException ex) {
      log.warn("[Game] StageClear license update skipped stage={} diff={}: {}", stageId, difficulty, ex.getMessage());
    }
    try {
      DailyMissionSync.stageCleared(game.ctx, session, stageId, runId);
    } catch (RuntimeException ex) {
      log.warn("[Game] StageClear daily mission sync skipped stage={}: {}", stageId, ex.getMessage());
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean rowExists(Connection conn, String sql, long charId, String runId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setString(2, runId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static String sha256Short(byte[] body) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(body);
      return HexFormat.of().formatHex(digest, 0, 8);
    } catch (Exception ex) {
      throw new IllegalStateException("SHA-256 unavailable", ex);
    }
  }

  static void onRequestAdditionalNpcPop(GameHandler game, Session clientSession, Packet packet) {
    clientSession.stageRoom().waves().handle(game.ctx, clientSession, packet);
  }

  static CharacterDao.Character charOf(GameHandler game, Session clientSession) {
    try {
      return clientSession.characterId() > 0
          ? game.ctx.characters().findById((long) clientSession.characterId())
          : null;
    } catch (RuntimeException runtimeException) {
      return null;
    }
  }

  static void onDestroyActors(GameHandler game, Session clientSession, Packet packet) {
    int[] numbers =
        clientSession.stageRoom().combat().isBossSector(clientSession)
                && clientSession.stageRoom().combat().settlementDone()
            ? clientSession.stageRoom().combat().aliveSerials()
            : new int[0];
    byte[] destroyActorsReply = CombatHandler.buildDestroyActorsReply(packet.body(), numbers);
    if (numbers.length > 0) {
      clientSession.stageRoom().combat().markDestroyed(numbers);
      log.info("[Game]   ★领主区剩余小怪 {} 只已并入 BOSS 销毁应答：{}", numbers.length, Arrays.toString(numbers));
    }

    if (GameHandler.OFFICIAL_ONLY) {
      if (destroyActorsReply != null) {
        log.info("[combat] （Phase 1：跳过自加帧 0xF7C0 DestroyActors 应答 {}B）", destroyActorsReply.length);
      }
    } else if (destroyActorsReply != null) {
      game.ctx.sendPacket(clientSession, new Packet(63424, destroyActorsReply));
    }

    boolean enabled = false;
    byte[] currentBody = packet.body();
    int index =
        currentBody != null && currentBody.length >= 12
            ? CombatHandler.readU32Static(currentBody, 4)
            : 0;
    int currentIndex = currentBody != null ? Math.max(0, (currentBody.length - 8 - 8 - 3) / 4) : 0;

    for (int localIndex = 0; localIndex < Math.min(index, currentIndex); localIndex++) {
      if (clientSession
          .stageRoom()
          .combat()
          .onActorDestroyed(
              clientSession, CombatHandler.readU32Static(currentBody, 8 + localIndex * 4))) {
        enabled = true;
      }
    }

    game.questSync.drainDeaths(clientSession);
    MonsterLootSync.drain(game.ctx, clientSession);
    MonsterExperienceSync.drain(game.ctx, clientSession);
    if (clientSession.monsterDeathOpenedDoor()) {
      clientSession.monsterDeathOpenedDoor(false);
      enabled = true;
    }

    if (enabled) {
      if (clientSession.stageRoom().combat().isBossSector(clientSession)) {
        log.info("[combat] ★领主区清场 ⇒ 不发送回退门；下发结算（0xBA2A）");
      } else if (GameHandler.OFFICIAL_ONLY) {
        log.info("[combat] （Phase 1：跳过自加帧 0x3D5E SectorClear + 0x43D1 EnableWarpGate）");
      } else {
        sendWarpGateOpen(game, clientSession, "0x8C56");
      }
    }

    sendStageClearSettlement(game, clientSession);
  }

  static void onProjectileHit(GameHandler game, Session clientSession, Packet packet) {
    org.jfzr.combat.CombatFeedbackSync.start(game.ctx, clientSession);
    int onHitReport =
        clientSession
            .stageRoom()
            .combat()
            .onHitReport(
                clientSession,
                packet.body(),
                (number, payload) ->
                    game.ctx.sendPacket(clientSession, new Packet(number, payload)));
    org.jfzr.combat.CombatFeedbackSync.flush(game.ctx, clientSession);
    game.questSync.drainDeaths(clientSession);
    MonsterLootSync.drain(game.ctx, clientSession);
    MonsterExperienceSync.drain(game.ctx, clientSession);
    clientSession.combatHits(clientSession.combatHits() + onHitReport);
    log.info(
        "[combat] 0xA6B8 命中上报 len={} → 下发 0xE776 {} 次（累计 {}）",
        new Object[] {packet.bodyLength(), onHitReport, clientSession.combatHits()});
    if (clientSession.monsterDeathOpenedDoor()) {
      clientSession.monsterDeathOpenedDoor(false);
      sendWarpGateOpen(game, clientSession, "0xE776 HP\u5f52\u96f6");
    }

    if (clientSession.stageRoom().combat().towerWaveDue()) {
      for (Packet mob : clientSession.stageRoom().combat().tower().spawn(clientSession, true)) {
        game.ctx.sendPacket(clientSession, mob);
      }
    }
    sendStageClearSettlement(game, clientSession);
  }

  static void sendStageClearSettlement(GameHandler game, Session clientSession) {
    var room = clientSession.stageRoom();
    var combat = room.combat();
    long epoch = combat.settlementEpoch();
    room.runOnOwner(() -> settleOnOwner(game, clientSession, combat, epoch));
  }

  static void settleOnOwner(GameHandler game, Session clientSession, org.jfzr.protocol.StageCombatState state, long epoch) {
    long claim = state.reserveSettlement(epoch);
    if (claim < 0) {
      return;
    }

    var tower = state.tower();
    if (tower != null) {
      try {
        tower.prepareSettlement(game.ctx, clientSession);
      } catch (RuntimeException ex) {
        state.retrySettlement(claim);
        log.warn("[tower] reward preparation deferred; current settlement remains pending", ex);
        return;
      }
    }
    game.questSync.stageEvent(clientSession, true);
    game.stageSettlement.open(clientSession);
  }

  static void sendWarpGateOpen(GameHandler game, Session clientSession, String trigger) {
    if (GameHandler.OFFICIAL_ONLY) {
      log.info(
          "[Game] \uff08Phase 1\uff1a\u8df3\u8fc7\u81ea\u52a0\u5e27"
              + " 0x3D5E/0x43D1\uff0c\u89e6\u53d1={}\uff09",
          trigger);
    } else {
      game.ctx.sendPacket(
          clientSession, new Packet(15710, CombatHandler.buildSectorClear(0, "", false)));
      game.ctx.sendPacket(
          clientSession,
          new Packet(17361, CombatHandler.buildEnableWarpGate(CombatHandler.WARP_GATE_RESULT)));
      String currentStage = clientSession.currentStage();
      if (currentStage != null
          && !game.ctx.stageInfos().sectors(currentStage).isEmpty()
          && game.ctx.stageInfos().sectors(currentStage).stream()
              .allMatch(
                  sectorId ->
                      clientSession
                          .clearedSectors()
                          .contains(currentStage + "/" + sectorId))) {
        game.questSync.stageEvent(clientSession, true);
      }

      log.info(
          "[Game] ★★★已下发 0x3D5E SectorClear + 0x43D1 EnableWarpGate（开门，触发={}）",
          trigger);
    }
  }

  static void onCombatRecordOnly(GameHandler game, Session clientSession, Packet packet) {
    log.info(
        "[combat] 0x{} uplink len={}",
        Integer.toHexString(packet.opcode()).toUpperCase(),
        packet.bodyLength());
    forwardToReportListener(game.ctx, clientSession, packet);
  }

  private static void forwardToReportListener(GameContext ctx, Session session, Packet packet) {
    CombatReportListener listener = combatReportListener;
    if (listener == null) {
      return;
    }
    try {
      listener.onCombatUplink(ctx, session, packet);
    } catch (RuntimeException ex) {
      log.warn(
          "[combat] report listener failed for 0x{}: {}",
          Integer.toHexString(packet.opcode()).toUpperCase(),
          ex.getMessage());
    }
  }

  static void onPlayerStatusDelta(GameHandler game, Session clientSession, Packet packet) {
    clientSession
        .stageRoom()
        .combat()
        .onPlayerStatusDelta(
            clientSession,
            "0x" + Integer.toHexString(packet.opcode()).toUpperCase(),
            (number, payload) -> game.ctx.sendPacket(clientSession, new Packet(number, payload)));
  }
}
