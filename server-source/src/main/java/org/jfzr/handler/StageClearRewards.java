// 【模块职责】一次关卡完成只能结算一次：金币、经验、许可、已启用日常与通关账本共用同一事务。
// 【上游入口与下游输出】正常副本路由交入选中角色；提交成功才向该会话发布奖励、执照与回执。
// 【线程模型与不变量】同一连接持有立即写事务；角色或经验落盘失败，金币和账本必须一起回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】改奖励需同时检查第一次、重复与数据库中途失败；不改原数值。
package org.jfzr.handler;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.balance.StageLedger;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.StageLicenseClear;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.economy.zenith.StageGoldJournal;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.expansion.l016.L016SharedRunKeyResolver;
import org.jfzr.feature.DailyMissionSync;
import org.jfzr.feature.DailyMissionRules;
import org.jfzr.feature.DailyMissionService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12WaveRouter;

import org.jfzr.feature.StageG12LifecycleBridge;
import org.jfzr.game.StageLicenseSync;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyModels;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.Hex;
import static org.jfzr.handler.GameHandler.log;
import static org.jfzr.handler.OpcodeCatalog.*;

final class StageClearRewards {
  private StageClearRewards() {}

  record ClearCommitResult(
      boolean committed,
      boolean alreadyCleared,
      boolean licenseRecorded,
      long goldBefore,
      long goldAfter,
      long expGranted,
      CharacterProgressionDao.Change progression,
      String difficulty) {}

  static void handle(GameHandler game, Session clientSession, Packet packet) {
    byte[] currentBody = packet.body() == null ? new byte[0] : packet.body();
    log.info("[Game] StageClear(0x3BBF) len={} body={}",
        currentBody.length, Hex.toHex(currentBody, 0, Math.min(currentBody.length, 60)));
    String stageId = clientSession.currentStage();
    byte[] ackBody = currentBody;
    if (!clientSession.villageEntry() && stageId != null && !stageId.isBlank()) {
      ackBody = settleDungeonClear(game, clientSession, stageId, currentBody);
      if (ackBody == null) {
        return;
      }
    }
    game.ctx.sendPacket(clientSession, new Packet(F_STAGE_CLEAR, ackBody));
    log.info("[Game] StageClear -> 0x2245 ack ({}B)", ackBody.length);
  }

  /** Only a committed reward or its already-committed replay can acknowledge a dungeon clear. */
  private static byte[] settleDungeonClear(
      GameHandler game, Session session, String stageId, byte[] body) {
    if (!hasClearAuthority(session, stageId)) {
      return null;
    }
    CharacterDao.Character character = CombatActionRouter.charOf(game, session);
    if (character == null) {
      return null;
    }
    String runId = session.dungeonRunId();
    float clearTimeSec = resolveAuthoritativeClearTimeSec(session, runId);
    byte[] ackBody = rewriteClearPlayTime(body, clearTimeSec);
    var result = commitStageClear(game, character.id(), runId, stageId,
        resolveDifficultyName(game, session.dungeonDifficulty()), clearTimeSec, ackBody);
    if (result.committed()) {
      publishClearUpdates(game, session, character, stageId, runId, result);
      return ackBody;
    }
    return result.alreadyCleared() ? ackBody : null;
  }

  static boolean hasClearAuthority(Session session, String stageId) {
    var combat = session.stageRoom().combat();
    boolean bossSector = combat.isBossSector(session);
    boolean settlementDone = combat.settlementDone();
    String runId = session.dungeonRunId();
    boolean hasRunId = runId != null && !runId.isBlank();
    if (!bossSector || !settlementDone || !hasRunId) {
      log.warn(
          "[Game] StageClear rejected char={} stage={} sector={} isBossSector={} settlementDone={} hasRunId={}",
          session.characterId(),
          stageId,
          session.combatSector(),
          bossSector,
          settlementDone,
          hasRunId);
      return false;
    }
    return true;
  }

  static float resolveAuthoritativeClearTimeSec(Session session, String runId) {
    Long startedAtNanos = StageLifecycleRouter.runStartNanos(session, runId);
    if (startedAtNanos != null) {
      return Math.max(0L, System.nanoTime() - startedAtNanos) / 1_000_000_000.0F;
    }
    long startedAtMillis = session.dungeonRunStartedAtMillis();
    if (startedAtMillis > 0L) {
      return Math.max(0L, System.currentTimeMillis() - startedAtMillis) / 1000.0F;
    }
    log.warn("[Game] StageClear missing run start clock char={} stage={} run={}",
        session.characterId(), session.currentStage(), runId);
    return 0.0F;
  }

  static byte[] rewriteClearPlayTime(byte[] body, float clearTimeSec) {
    if (body == null || body.length < 4) {
      return body == null ? new byte[0] : body.clone();
    }
    byte[] rewritten = body.clone();
    ByteBuffer.wrap(rewritten, 0, 4).order(ByteOrder.LITTLE_ENDIAN).putFloat(clearTimeSec);
    return rewritten;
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

  private static ClearCommitResult commitStageClear(GameHandler game, long charId, String runId,
      String stageId, String difficulty, float clearTimeSec, byte[] body) {
    try (Connection conn = game.ctx.database().open()) {
      var daily = DailyMissionSync.forStageSettlement(game.ctx);
      return commit(conn, charId, runId, stageId, difficulty, clearTimeSec, body, daily);
    } catch (Exception failure) {
      log.warn(
          "[Game] StageClear settlement failed char={} run={}: {}",
          charId,
          runId,
          failure.getMessage());
      return new ClearCommitResult(false, false, false, 0L, 0L, 0L, null, difficulty);
    }
  }

  static ClearCommitResult commit(
      Connection conn,
      long charId,
      String runId,
      String stageId,
      String difficulty,
      float seconds,
      byte[] body)
      throws Exception {
    return commit(conn, charId, runId, stageId, difficulty, seconds, body, null);
  }

  static ClearCommitResult commit(
      Connection conn,
      long charId,
      String runId,
      String stageId,
      String difficulty,
      float seconds,
      byte[] body,
      DailyMissionService daily)
      throws Exception {
    try (Statement setup = conn.createStatement()) {
      setup.execute("PRAGMA busy_timeout=5000");
      ensureClearCommitTable(setup);
    }
    try (var tx = new org.jfzr.feature.WriteTxn(conn)) {
      var result = executeClearTxn(conn, charId, runId, stageId, difficulty, seconds, body);
      if (result.committed()) {
        if (daily != null) {
          daily.record(conn, charId, "clear:" + runId, DailyMissionRules.Event.STAGE_CLEAR, stageId);
        }
        verifyClearCommit(conn, charId, runId, stageId, seconds, body, result);
      }
      tx.commit();
      return result;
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
      Connection conn,
      long charId,
      String runId,
      String stageId,
      String difficulty,
      float clearTimeSec,
      byte[] body)
      throws Exception {
    if (rowExists(
        conn,
        "SELECT 1 FROM stage_clear_commit WHERE character_id=? AND run_id=?",
        charId,
        runId)) {
      return new ClearCommitResult(false, true, false, 0L, 0L, 0L, null, difficulty);
    }
    boolean settledByCard = alreadySettledByCard(conn, charId, runId);
    long[] rewards =
        settledByCard ? new long[] {0L, 0L} : readStageClearRewards(conn, stageId, difficulty);
    long expAward = rewards[0];
    long goldAward = rewards[1];
    long goldBefore = readCharacterGold(conn, charId);
    long goldAfter =
        goldAward > 0L ? applyCharacterGold(conn, charId, goldBefore, goldAward) : goldBefore;
    CharacterProgressionDao.Change prog =
        expAward > 0L
            ? CharacterProgressionDao.grant(
                conn, charId, "stage:clear:" + runId, expAward, "STAGE_CLEAR")
            : null;
    long appliedExp = prog != null && prog.applied() ? prog.amount() : 0L;
    boolean licenseRecorded =
        StageLicenseClear.record(conn, charId, runId, stageId, difficulty)
            == StageLicenseClear.Result.RECORDED;
    long goldDelta = goldAfter - goldBefore;
    insertClearCommit(
        conn, charId, runId, stageId, difficulty, clearTimeSec, appliedExp, goldDelta, body);
    if (UnifiedGameLedgerRepository.enabled() && goldDelta > 0L) {
      StageGoldJournal.recordClear(conn, charId, runId, goldBefore, goldAfter, goldDelta);
    }
    return new ClearCommitResult(
        true, false, licenseRecorded, goldBefore, goldAfter, appliedExp, prog, difficulty);
  }

  private static void insertClearCommit(Connection conn, long charId, String runId, String stageId,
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
      if (ps.executeUpdate() != 1) {
        throw new SQLException("Stage-clear receipt was not persisted");
      }
    }
  }

  // Verify the final transaction state after daily progress as well as the original core writes.
  private static void verifyClearCommit(Connection conn, long charId, String runId,
      String stageId, float seconds, byte[] body, ClearCommitResult result) throws SQLException {
    String sql = """
        SELECT stage_id,difficulty,clear_time_sec,clear_exp,clear_gold,body_hash
        FROM stage_clear_commit WHERE character_id=? AND run_id=?
        """;
    try (var query = conn.prepareStatement(sql)) {
      query.setLong(1, charId);
      query.setString(2, runId);
      try (var row = query.executeQuery()) {
        if (!row.next() || !matchesClearCommit(row, stageId, seconds, body, result)) {
          throw new SQLException("Stage-clear receipt was not persisted");
        }
      }
    }
    if (readCharacterGold(conn, charId) != result.goldAfter()) {
      throw new SQLException("Stage-clear gold was not persisted");
    }
  }

  private static boolean matchesClearCommit(ResultSet row, String stageId, float seconds,
      byte[] body, ClearCommitResult result) throws SQLException {
    return stageId.equals(row.getString(1))
        && result.difficulty().equals(row.getString(2))
        && row.getFloat(3) == seconds
        && row.getLong(4) == result.expGranted()
        && row.getLong(5) == result.goldAfter() - result.goldBefore()
        && sha256Short(body).equals(row.getString(6));
  }

  private static boolean alreadySettledByCard(Connection conn, long charId, String runId)
      throws SQLException {
    if (tableExists(conn, "p3_stage_ledger")
        && rowExists(
            conn,
            "SELECT 1 FROM p3_stage_ledger WHERE character_id=? AND run_id=? LIMIT 1",
            charId,
            runId)) {
      return true;
    }
    return tableExists(conn, "stage_settlement_run")
        && rowExists(
            conn,
            "SELECT 1 FROM stage_settlement_run WHERE character_id=? AND run_id=? AND claimed_at IS NOT NULL LIMIT 1",
            charId,
            runId);
  }

  private static long[] readStageClearRewards(Connection conn, String stageId, String difficulty)
      throws SQLException {
    if (!tableExists(conn, "StageInfo")) {
      return new long[] {0L, 0L};
    }
    boolean hasDiff = tableExists(conn, "StageDifficultySettingInfo");
    String sql =
        hasDiff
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
          StageLedger.net(baseExp, rs.getString(3)), StageLedger.net(baseGold, rs.getString(4))
        };
      }
    }
  }

  private static long readCharacterGold(Connection conn, long charId) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setLong(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new SQLException("Selected stage-clear character does not exist");
        }
        return rs.getLong(1);
      }
    }
  }

  private static long applyCharacterGold(Connection conn, long charId, long before, long delta)
      throws SQLException {
    if (before < 0L || before > Integer.MAX_VALUE || delta < 0L) {
      throw new IllegalStateException("Stage-clear gold exceeds native range");
    }
    long updated = Math.addExact(before, delta);
    if (updated > Integer.MAX_VALUE) {
      throw new IllegalStateException("Stage-clear gold exceeds native range");
    }
    try (PreparedStatement ps =
        conn.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
      ps.setLong(1, updated);
      ps.setLong(2, charId);
      if (ps.executeUpdate() != 1) {
        throw new SQLException("Stage-clear character changed during transaction");
      }
    }
    return updated;
  }

  private static void publishClearUpdates(
      GameHandler game,
      Session session,
      CharacterDao.Character character,
      String stageId,
      String runId,
      ClearCommitResult result) {
    if (result.goldAfter() != result.goldBefore()) {
      game.ctx.sendRaw(
          session,
          new Packet(
              9317,
              ProgressionSync.playerInfo(
                  character.name(), 3, result.goldAfter(), result.goldBefore(), 1)));
    }
    if (result.progression() != null
        && result.progression().applied()
        && result.progression().amount() > 0L) {
      ProgressionSync.publish(game.ctx, session, result.progression());
    }
    if (result.licenseRecorded()) {
      try {
        StageLicenseSync.publish(game.ctx, session);
      } catch (RuntimeException notification) {
        log.warn(
            "[Game] Stage-clear license is saved; refresh notification failed stage={}",
            stageId,
            notification);
      }
    }
    try {
      StageG12LifecycleBridge.onStageEnded(game.ctx.database(), session);
    } catch (RuntimeException watchCloseFailure) {
      log.warn(
          "[Game] Stage-clear committed; watchable room close failed stage={} char={}",
          stageId,
          session.characterId(),
          watchCloseFailure);
    }
    dispatchPostClearRankingAndMentorHooks(game, session, character, stageId, runId);
  }

  private static void dispatchPostClearRankingAndMentorHooks(
      GameHandler game,
      Session session,
      CharacterDao.Character character,
      String stageId,
      String runId) {
    if (game == null || game.ctx == null || game.ctx.database() == null || character == null) {
      return;
    }
    P12WaveStateDao stateDao =
        new P12WaveStateDao(
            game.ctx.database(), P12WaveRouter.batchEngineFor(game.ctx.database()));
    try {
      StageG12LifecycleBridge.syncPendingClearsForCharacter(
          stateDao, (int) character.id(), session);
    } catch (RuntimeException failure) {
      log.warn(
          "[Game] Stage-clear G12 ranking sync failed char={} stage={}: {}",
          character.id(),
          stageId,
          failure.getMessage());
    }
    dispatchPartyMentorMilestoneHook(game, session, character, stageId, runId, stateDao);
  }

  private static void dispatchPartyMentorMilestoneHook(
      GameHandler game,
      Session session,
      CharacterDao.Character character,
      String stageId,
      String runId,
      P12WaveStateDao stateDao) {
    if (!Boolean.parseBoolean(System.getProperty("jfzr.ranking.mentorHookWrite", "true"))
        || game.partyService == null
        || stageId == null
        || stageId.isBlank()
        || runId == null
        || runId.isBlank()) {
      return;
    }
    int actorId = (int) character.id();
    PartyModels.PartySnapshot party = game.partyService.getMyPartyInfo(actorId);
    if (party == null) {
      return;
    }
    PartyDungeonSync sync = game.partyService.dungeonSync();
    if (sync == null) {
      return;
    }
    PartyDungeonSync.RunSnapshot runSnap = sync.snapshot(party.partySerial());
    if (runSnap == null
        || runSnap.completed()
        || runSnap.runId() == null
        || runSnap.runId().isBlank()
        || !matchesPartyRunStage(sync, runSnap, stageId)) {
      return;
    }
    Map<Integer, Long> disconnected = sync.disconnectedMembers(party.partySerial());
    List<Long> eligibleMembers =
        collectEligiblePartyClearMembers(game, session, actorId, stageId, runSnap, disconnected);
    if (eligibleMembers.size() < 2) {
      return;
    }
    String sharedRunKey = L016SharedRunKeyResolver.partyRunKey(party.partySerial(), runSnap.runId());
    String clearKey = "stage-clear:" + sharedRunKey + ":" + stageId;
    try {
      P12SocialService.onPartyStageCleared(stateDao, eligibleMembers, 10, clearKey);
    } catch (RuntimeException failure) {
      log.warn(
          "[Game] Stage-clear mentor milestone hook failed char={} clearKey={}: {}",
          character.id(),
          clearKey,
          failure.getMessage());
    }
  }

  private static boolean matchesPartyRunStage(
      PartyDungeonSync sync, PartyDungeonSync.RunSnapshot runSnap, String stageId) {
    String runStageId = runSnap.stageId();
    if (runStageId == null || runStageId.isBlank()) {
      return true;
    }
    if (stageId.equals(runStageId)) {
      return true;
    }
    PartyDungeonSync.MazeRunSnapshot mazeSnap = sync.getMazeRunSnapshot(runSnap.partySerial());
    return mazeSnap != null && stageId.equals(mazeSnap.branchStageId());
  }

  private static List<Long> collectEligiblePartyClearMembers(
      GameHandler game,
      Session actorSession,
      int actorId,
      String stageId,
      PartyDungeonSync.RunSnapshot runSnap,
      Map<Integer, Long> disconnected) {
    Map<Integer, PartyDungeonSync.MemberVitals> vitals = runSnap.memberVitals();
    if (actorId <= 0 || vitals == null || vitals.size() < 2) {
      return List.of();
    }
    Map<Integer, Long> disconnectedMap = disconnected == null ? Map.of() : disconnected;
    Set<Integer> runMemberIds = vitals.keySet();
    if (!runMemberIds.contains(actorId) || disconnectedMap.containsKey(actorId)) {
      return List.of();
    }
    Map<Integer, Session> liveByCharId = indexActiveGameSessions(game, actorSession, actorId);
    LinkedHashSet<Long> eligible = new LinkedHashSet<>();
    for (Integer memberId : runMemberIds) {
      if (memberId == null || memberId <= 0 || disconnectedMap.containsKey(memberId)) {
        continue;
      }
      if (isEligiblePartyMemberSession(liveByCharId.get(memberId), stageId)) {
        eligible.add((long) memberId);
      }
    }
    return new ArrayList<>(eligible);
  }

  private static Map<Integer, Session> indexActiveGameSessions(
      GameHandler game, Session actorSession, int actorId) {
    Map<Integer, Session> liveByCharId = new HashMap<>();
    if (game.ctx.sessions() != null) {
      for (Session peer : game.ctx.sessions().byStage(Stage.GAME)) {
        if (peer != null && peer.characterId() > 0 && peer.isLive() && !peer.isRevoked()) {
          liveByCharId.putIfAbsent(peer.characterId(), peer);
        }
      }
    }
    if (actorSession != null && actorSession.isLive() && !actorSession.isRevoked()) {
      liveByCharId.putIfAbsent(actorId, actorSession);
    }
    return liveByCharId;
  }

  private static boolean isEligiblePartyMemberSession(Session peer, String stageId) {
    if (peer == null || !peer.isLive() || peer.isRevoked() || peer.villageEntry()) {
      return false;
    }
    String peerRunId = peer.dungeonRunId();
    return stageId.equals(peer.currentStage()) && peerRunId != null && !peerRunId.isBlank();
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean rowExists(Connection conn, String sql, long charId, String runId)
      throws SQLException {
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
}
