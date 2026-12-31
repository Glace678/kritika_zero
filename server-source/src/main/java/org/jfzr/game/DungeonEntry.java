// 【模块职责】判断角色是否可进入申请的村庄或副本。
// 【上游入口与下游输出】GameHandler 提供原生入口结果和难度，使用角色、StageLicenseDao 与片段可合成性。
// 【线程模型与不变量】依赖当前会话身份和入口状态；拒绝返回空并发相应失败回执。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整等级区间须覆盖许可缺失、难度无效和村庄重复进入。

package org.jfzr.game;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.protocol.ItemHash;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.SoloEndgamePolicy;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageLicenseCodec;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.session.Session;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageEntryResourceTxn;
import org.jfzr.world.stage.StageReferences;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class DungeonEntry {
  private static final Logger log = LoggerFactory.getLogger(DungeonEntry.class);
  private static final Map<Session, EntryReceipt> RECEIPTS =
      Collections.synchronizedMap(new WeakHashMap<>());

  private DungeonEntry() {}

  public record Consumption(
      boolean usedFatigueTicket,
      boolean usedPlayCountTicket,
      int remainingDailyCount,
      String ticketId,
      boolean entryRecorded,
      boolean dailyLimited,
      ParallelMazeRules.Route mazeRoute) {
    public Consumption(
        boolean usedFatigueTicket,
        boolean usedPlayCountTicket,
        int remainingDailyCount,
        String ticketId,
        boolean entryRecorded,
        boolean dailyLimited) {
      this(
          usedFatigueTicket,
          usedPlayCountTicket,
          remainingDailyCount,
          ticketId,
          entryRecorded,
          dailyLimited,
          null);
    }

    static final Consumption NONE = new Consumption(false, false, 0, "", false, false, null);
  }

  private record EntryReceipt(int characterId, String stageId, Consumption consumption) {}

  static Consumption latestConsumption(Session session, String stageId) {
    if (session == null || session.characterId() <= 0 || stageId == null) {
      return null;
    }
    EntryReceipt receipt = RECEIPTS.get(session);
    if (receipt == null
        || receipt.characterId() != session.characterId()
        || !stageId.equals(receipt.stageId())) {
      return null;
    }
    return receipt.consumption();
  }

  public static void clearReceipt(Session session) {
    if (session != null) {
      RECEIPTS.remove(session);
    }
  }

  public static StageLicenseDao.Stage authorize(
      GameContext gameContext, Session clientSession, StartStagePacket.Result inputResult) {
    return authorize(gameContext, clientSession, inputResult, null);
  }

  /**
   * A single synchronous entrance may use its own level and difficulty read, never an
   * earlier entrance's values. This overload retains the exact same eligibility checks.
   */
  public static StageLicenseDao.Stage authorize(
      GameContext gameContext,
      Session clientSession,
      StartStagePacket.Result inputResult,
      Consumer<FrameInput> accepted) {
    return authorize(gameContext, clientSession, inputResult, null, accepted);
  }

  public static StageLicenseDao.Stage authorize(
      GameContext gameContext,
      Session clientSession,
      StartStagePacket.Result inputResult,
      Runnable beforeDebit,
      Consumer<FrameInput> accepted) {
    return authorize(gameContext, clientSession, inputResult, beforeDebit, null, accepted);
  }

  public static StageLicenseDao.Stage authorize(
      GameContext gameContext,
      Session clientSession,
      StartStagePacket.Result inputResult,
      Runnable beforeDebit,
      StageEntryResourceTxn.BeforeCommitHook beforeCommit,
      Consumer<FrameInput> accepted) {
    CharacterDao.Character character = clientSession.characterId() > 0
        ? gameContext.characters().findById(clientSession.characterId()) : null;
    if (character == null || inputResult == null) {
      return reject(gameContext, clientSession, character, 15, "invalid request");
    }
    var licenses = gameContext.stageLicenses();
    var stage = licenses.stageByHash(inputResult.handle());
    String difficulty = licenses.difficulty(inputResult.difficulty());
    if (stage == null || difficulty == null) {
      return reject(gameContext, clientSession, character, 15, "unknown stage hash or difficulty");
    }
    if ("VILLAGE".equals(stage.type()) && clientSession.villageEntry()) {
      return enterVillage(gameContext, clientSession, inputResult, accepted, character, stage, difficulty);
    }
    if (!"STAGE".equals(stage.type())) {
      return reject(gameContext, clientSession, character, 15, "not a playable dungeon");
    }
    if (!licenses.allowed(character.id(), stage.id(), difficulty)) {
      return reject(gameContext, clientSession, character, 9, "stage difficulty not unlocked");
    }
    if (org.jfzr.combat.ChaosTower.ID.equals(stage.id())
        && resolveChaosTowerDifficulty(gameContext, (int) character.id(), inputResult.difficulty()) <= 0) {
      return reject(gameContext, clientSession, character, 9, "chaos tower difficulty not unlocked");
    }
    if (!inRange(stage.enterLevels(), character.level())) {
      return reject(gameContext, clientSession, character, 15, "outside configured entry level range");
    }
    if (!org.jfzr.combat.ChaosTower.ID.equals(stage.id())
        && hasRandomSectors(gameContext, stage.id())) {
      return reject(gameContext, clientSession, character, StageLicenseCodec.BLOCK_STAGE,
          "random-sector stage requires persisted route plan");
    }
    var pose = practiceEntry(gameContext, clientSession, inputResult, character, stage.id(), difficulty);
    if (pose == null && !hasEntry(gameContext, stage.id(), (int) character.id(), inputResult.difficulty())) {
      return reject(gameContext, clientSession, character, 15,
          "no frame binding and content not synthesizable");
    }

    var mazeCheck = verifyMaze(gameContext, clientSession, character, stage.id(), inputResult);
    if (!mazeCheck.allowed()) {
      return reject(gameContext, clientSession, character, 15, mazeCheck.reason());
    }
    if (!runBeforeDebit(beforeDebit, character, stage.id())) {
      return reject(gameContext, clientSession, character, 15, "pre-debit preparation failed");
    }
    String originVillage = clientSession.villageEntry() ? clientSession.currentStage() : null;
    StageLicenseDao.ReturnPoint returnPoint =
        clientSession.villageEntry() ? VillageReturnSync.departure(clientSession) : null;
    Consumption consumption = consumeResources(
        gameContext, clientSession, character, stage.id(), difficulty, originVillage, returnPoint, mazeCheck,
        beforeCommit);
    if (consumption == null) {
      return reject(gameContext, clientSession, character, 15, "insufficient entry resources");
    }
    logAuthorization(character, inputResult, stage, difficulty);
    return deliver(
        gameContext, clientSession, inputResult, accepted, character, stage, difficulty, pose, mazeCheck, consumption);
  }

  public static Consumption authorizeCrossStage(
      GameContext gameContext,
      Session clientSession,
      String stageId,
      String difficulty,
      String fromStage) {
    return authorizeCrossStage(gameContext, clientSession, stageId, difficulty, fromStage, null);
  }

  public static Consumption authorizeCrossStage(
      GameContext gameContext,
      Session clientSession,
      String stageId,
      String difficulty,
      String fromStage,
      StageEntryResourceTxn.BeforeCommitHook beforeCommit) {
    CharacterDao.Character character = clientSession.characterId() > 0
        ? gameContext.characters().findById(clientSession.characterId()) : null;
    if (character == null || stageId == null || stageId.isBlank()) {
      reject(gameContext, clientSession, character, 15, "invalid cross-stage request");
      return null;
    }
    var maze = gameContext.stageInfos().catalog().references().maze();
    var mazeCheck = ParallelMazeRules.verifyEntry(maze, stageId, false, 0, 0, 0, false, 0L);
    if (!mazeCheck.allowed()) {
      reject(gameContext, clientSession, character, 15, mazeCheck.reason());
      return null;
    }
    String originVillage = clientSession.villageEntry() ? fromStage : null;
    StageLicenseDao.ReturnPoint returnPoint =
        clientSession.villageEntry() ? VillageReturnSync.departure(clientSession) : null;
    Consumption consumption = consumeResources(
        gameContext, clientSession, character, stageId, difficulty, originVillage, returnPoint, mazeCheck, beforeCommit);
    if (consumption == null) {
      reject(gameContext, clientSession, character, 15, "insufficient cross-stage entry resources");
      return null;
    }
    return consumption;
  }

  private static boolean runBeforeDebit(
      Runnable beforeDebit, CharacterDao.Character character, String stageId) {
    if (beforeDebit == null) {
      return true;
    }
    try {
      beforeDebit.run();
      return true;
    } catch (IllegalArgumentException | IllegalStateException failure) {
      log.warn("[dungeon-entry] pre-debit preparation failed char={} stage={}: {}",
          character.id(), stageId, failure.getMessage());
      return false;
    }
  }

  private static StageLicenseDao.Stage reject(GameContext game, Session player,
      CharacterDao.Character character, int flag, String reason) {
    String name = character == null ? "" : character.name();
    game.sendPacket(player, new Packet(1293, StageLicenseCodec.failure(name, flag)));
    log.warn("[dungeon-entry] rejected char={} reason={} result={}", player.characterId(), reason, flag);
    return null;
  }

  private static StageLicenseDao.Stage enterVillage(GameContext game, Session player,
      StartStagePacket.Result request, Consumer<FrameInput> accepted, CharacterDao.Character character,
      StageLicenseDao.Stage stage, String difficulty) {
    if (!hasVillageLicense(game, player, character, stage)) {
      game.sendPacket(player, new Packet(3695,
          RoleListBuilder.wstr("尚未解锁该城镇，所需等级：" + stage.minimumLevel())));
      game.sendPacket(player, new Packet(1293, StageLicenseCodec.failure(character.name(), 9)));
      return null;
    }
    var nonMaze = new ParallelMazeRules.EntryCheck(true, "village", null, 0, 0, false);
    return deliver(game, player, request, accepted, character, stage, difficulty, null, nonMaze, Consumption.NONE);
  }

  public static boolean allowCrossStage(
      GameContext gameContext, Session session, String stageId, int difficultyWire,
      String difficulty, boolean toVillage) {
    CharacterDao.Character character = session.characterId() > 0
        ? gameContext.characters().findById(session.characterId()) : null;
    if (character == null || stageId == null || stageId.isBlank()) {
      log.warn("[dungeon-entry] cross-stage denied char={} stage={} reason=invalid character or stage",
          session.characterId(), stageId);
      return false;
    }
    StageLicenseDao.Stage stage = gameContext.stageLicenses().stageByHash(ItemHash.of(stageId));
    if (stage == null || !stageId.equals(stage.id())) {
      log.warn("[dungeon-entry] cross-stage denied char={} stage={} reason=unknown stage",
          character.id(), stageId);
      return false;
    }
    if (toVillage) {
      return allowVillageCrossStage(gameContext, session, character, stage);
    }
    return allowDungeonCrossStage(gameContext, character, stage, difficultyWire, difficulty);
  }

  private static boolean allowVillageCrossStage(
      GameContext game, Session player, CharacterDao.Character character, StageLicenseDao.Stage stage) {
    if (!"VILLAGE".equalsIgnoreCase(stage.type())) {
      log.warn("[dungeon-entry] cross-stage denied char={} stage={} reason=not a village",
          character.id(), stage.id());
      return false;
    }
    if (!hasVillageLicense(game, player, character, stage)) {
      log.warn("[dungeon-entry] cross-stage denied char={} stage={} reason=village not unlocked",
          character.id(), stage.id());
      return false;
    }
    return true;
  }

  private static boolean allowDungeonCrossStage(
      GameContext game, CharacterDao.Character character, StageLicenseDao.Stage stage,
      int difficultyWire, String difficulty) {
    if (!"STAGE".equalsIgnoreCase(stage.type()) || difficulty == null || difficulty.isBlank()) {
      log.warn("[dungeon-entry] cross-stage denied char={} stage={} reason=invalid stage or difficulty",
          character.id(), stage.id());
      return false;
    }
    if (!game.stageLicenses().allowed(character.id(), stage.id(), difficulty)) {
      log.warn("[dungeon-entry] cross-stage denied char={} stage={} diff={} reason=no license",
          character.id(), stage.id(), difficulty);
      return false;
    }
    if (!inRange(stage.enterLevels(), character.level())) {
      log.warn("[dungeon-entry] cross-stage denied char={} stage={} level={} range={} reason=out of level range",
          character.id(), stage.id(), character.level(), stage.enterLevels());
      return false;
    }
    if (!hasEntry(game, stage.id(), (int) character.id(), difficultyWire)) {
      log.warn("[dungeon-entry] cross-stage denied char={} stage={} reason=missing usable entry",
          character.id(), stage.id());
      return false;
    }
    return true;
  }

  private static boolean hasVillageLicense(
      GameContext game, Session player, CharacterDao.Character character, StageLicenseDao.Stage stage) {
    return stage.id().equals(player.currentStage())
        || game.stageLicenses().refresh(character.id()).stream()
            .anyMatch(license -> license.stageId().equals(stage.id()));
  }

  private static VerifiedPracticeEntry.Pose practiceEntry(
      GameContext game, Session owner, StartStagePacket.Result request,
      CharacterDao.Character character, String stage, String difficulty) {
    boolean owned = owner.villageEntry() && owner.accountId() > 0
        && owner.accountId() == character.accountId()
        && !owner.shutdownRequested() && !owner.switchChannelRequested();
    boolean ordinary = !request.restart() && !request.intrusionItem() && request.parallelMazeStep() == 0
        && request.affixLevel() == 0 && request.gateName().isBlank() && "NORMAL".equals(difficulty);
    if (!owned || !ordinary) {
      return null;
    }
    return VerifiedPracticeEntry.authorizedPose(game, stage, "Sector01");
  }

  private static StageLicenseDao.Stage deliver(
      GameContext context,
      Session session,
      StartStagePacket.Result request,
      Consumer<FrameInput> accepted,
      CharacterDao.Character character,
      StageLicenseDao.Stage stage,
      String difficulty,
      VerifiedPracticeEntry.Pose pose,
      ParallelMazeRules.EntryCheck mazeCheck,
      Consumption consumption) {
    if (accepted == null) {
      return stage;
    }
    var frame = new FrameInput(
        context, session, request, character, stage, difficulty, pose, mazeCheck, consumption);
    try {
      accepted.accept(frame);
    } finally {
      frame.active = false;
    }
    return stage;
  }

  /** Owned by this dispatch, never retained by the session, a global cache or a later request. */
  public static final class FrameInput {
    private final Thread worker = Thread.currentThread();
    private final GameContext context;
    private final Session owner;
    private final StartStagePacket.Result request;
    private final StageLicenseDao.Stage destination;
    private final long account;
    private final long role;
    private final int level;
    private final String difficulty;
    private final VerifiedPracticeEntry.Pose practicePose;
    private final int verifiedMazeStep;
    private final int verifiedAffixLevel;
    private final boolean verifiedIntrusionItem;
    private final Consumption consumption;
    private boolean active = true;

    private FrameInput(
        GameContext context, Session owner, StartStagePacket.Result request,
        CharacterDao.Character character, StageLicenseDao.Stage destination, String difficulty,
        VerifiedPracticeEntry.Pose pose, ParallelMazeRules.EntryCheck mazeCheck, Consumption consumption) {
      this.context = context;
      this.owner = owner;
      this.request = request;
      this.destination = destination;
      // The gateway wire account is not the persistent role owner key.
      this.account = owner.accountId();
      this.role = character.id();
      this.level = character.level();
      this.difficulty = difficulty;
      this.practicePose = pose;
      this.verifiedMazeStep = mazeCheck.verifiedStep();
      this.verifiedAffixLevel = mazeCheck.verifiedAffixLevel();
      this.verifiedIntrusionItem = mazeCheck.verifiedIntrusionItem();
      this.consumption = consumption;
    }

    public void bindPractice(GameContext game, Session player, StartStagePacket.Result packet) {
      if (practicePose != null) {
        check(game, player, packet);
        VerifiedPracticeEntry.bind(player, practicePose);
      }
    }

    public StageLicenseDao.Stage stage() { return destination; }
    public boolean entryRecorded() { return consumption.entryRecorded(); }
    public Consumption consumption() { return consumption; }
    public int verifiedMazeStep() { return verifiedMazeStep; }
    public ParallelMazeRules.Route verifiedMazeRoute() { return consumption.mazeRoute(); }
    int verifiedAffixLevel() { return verifiedAffixLevel; }
    boolean verifiedIntrusionItem() { return verifiedIntrusionItem; }

    void check(GameContext game, Session player, StartStagePacket.Result packet) {
      if (Thread.currentThread() != worker || !active || game != context || player != owner
          || packet != request) {
        throw new IllegalStateException("Entry frame is not part of this dispatch");
      }
      if (role != player.characterId() || account != player.accountId()
          || !destination.id().equals(player.currentStage())
          || request.difficulty() != player.dungeonDifficulty()) {
        throw new IllegalStateException("Entry frame no longer matches the selected stage or role");
      }
    }

    int level() { return level; }
    String difficulty() { return difficulty; }
  }

  private static ParallelMazeRules.EntryCheck verifyMaze(
      GameContext game, Session session, CharacterDao.Character character,
      String stageId, StartStagePacket.Result request) {
    var maze = game.stageInfos().catalog().references().maze();
    boolean isMazeStage = maze != null && stageId != null && maze.id().equals(stageId);
    long combatPower = 0L;
    int maxUnlockedStep = 0;
    if (isMazeStage) {
      combatPower = serverCombatPower(game, session, character);
      maxUnlockedStep = queryMaxUnlockedMazeStep(game.database(), character.id(), maze);
    }
    return ParallelMazeRules.verifyEntry(
        maze,
        stageId,
        isMazeStage,
        maxUnlockedStep,
        request.parallelMazeStep(),
        request.affixLevel(),
        request.intrusionItem(),
        combatPower);
  }

  static int queryMaxUnlockedMazeStep(Database db, long characterId, StageReferences.Maze maze) {
    int baseline = ParallelMazeRules.initialUnlockedStep(maze);
    if (db == null || characterId <= 0L || maze == null) {
      return baseline;
    }
    try (Connection conn = db.open()) {
      if (!tableExists(conn, "party_maze_progress")) {
        log.warn(
            "[dungeon-entry] party_maze_progress table missing char={}, falling back to baseline={}",
            characterId, baseline);
        return baseline;
      }
      return readPersistedMazeStep(conn, characterId, baseline);
    } catch (SQLException | RuntimeException failure) {
      log.warn(
          "[dungeon-entry] maze unlock lookup failed char={}, falling back to baseline={}: {}",
          characterId, baseline, failure.getMessage());
      return baseline;
    }
  }

  private static int readPersistedMazeStep(Connection conn, long characterId, int baseline)
      throws SQLException {
    String sql = "SELECT max_unlocked_step FROM party_maze_progress WHERE character_id = ?";
    try (var ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? Math.max(baseline, rs.getInt(1)) : baseline;
      }
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (var ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (var rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long serverCombatPower(
      GameContext game, Session session, CharacterDao.Character character) {
    try {
      return org.jfzr.protocol.TownCombatPowerSync
          .computeAuthoritativeCombatPower(game, session, character)
          .orElse(0L);
    } catch (RuntimeException failure) {
      log.warn("[dungeon-entry] combat power calculation failed char={}: {}", character.id(), failure.getMessage());
      return 0L;
    }
  }

  private static Consumption consumeResources(
      GameContext game, Session session, CharacterDao.Character character, String stageId,
      String difficulty, String originVillage, StageLicenseDao.ReturnPoint returnPoint,
      ParallelMazeRules.EntryCheck mazeCheck, StageEntryResourceTxn.BeforeCommitHook beforeCommit) {
    var db = game.database();
    boolean enforceFatigue = !db.solo().enabled() || StageEntryResourceTxn.enforceFatigueInSolo(game.stageInfos());
    int fatigueCost = enforceFatigue ? StageEntryResourceTxn.fatigueCostForStage(game.stageInfos(), stageId) : 0;
    int maxDaily = maxDailyPlayCount(game, stageId);
    var maze = game.stageInfos().catalog().references().maze();
    SoloEndgamePolicy.Mode endgameMode = db.solo().enabled()
        ? SoloEndgamePolicy.modeForStage(stageId, maze == null ? null : maze.id()) : null;
    if (fatigueCost <= 0
        && maxDaily <= 0
        && endgameMode == null
        && mazeCheck.step() == null
        && beforeCommit == null) {
      RECEIPTS.put(session, new EntryReceipt((int) character.id(), stageId, Consumption.NONE));
      return Consumption.NONE;
    }
    VipEffectsDao.Active vip = fatigueCost > 0
        ? new VipEffectsDao(db).activeForCharacter(character.id()) : null;
    LocalDate day = DailyGrants.businessDay();
    var req = new StageEntryResourceTxn.Request(
        character.id(), stageId, difficulty, originVillage, returnPoint, day, fatigueCost, vip,
        maxDaily, endgameMode, game.config().effectiveResourceRoot(), maze, mazeCheck);
    try {
      var out = StageEntryResourceTxn.execute(db, game.stageInfos(), req, beforeCommit);
      if (out == null) {
        return null;
      }
      var summary = new Consumption(
          out.usedFatigueTicket(), out.usedPlayCountTicket(), out.remainingDailyCount(),
          out.ticketId(), out.entryRecorded(), out.dailyLimited(), out.mazeRoute());
      RECEIPTS.put(session, new EntryReceipt((int) character.id(), stageId, summary));
      return summary;
    } catch (SQLException | RuntimeException failure) {
      log.warn("[dungeon-entry] resource transaction rejected char={} stage={}: {}",
          character.id(), stageId, failure.getMessage());
      return null;
    }
  }

  private static int maxDailyPlayCount(GameContext game, String stageId) {
    StageEntryIndex index = game.stageEntryIndex();
    String raw = index != null ? index.lookup(stageId).dailyLimit()
        : StageEntryResourceTxn.readStageColumn(game.database(), "MaxDailyPlayCount", stageId);
    return StageEntryResourceTxn.parsePositiveInt(raw);
  }

  private static void logAuthorization(
      CharacterDao.Character character,
      StartStagePacket.Result request,
      StageLicenseDao.Stage stage,
      String difficulty) {
    log.info(
        "[dungeon-entry] authorized char={} hash={} stage={} difficulty={} gate={} restart={}",
        new Object[] {
          character.id(),
          request.handleHex(),
          stage.id(),
          difficulty,
          request.gateName(),
          request.restart()
        });
  }

  public static boolean hasRandomSectors(GameContext gameContext, String stage) {
    StageEntryIndex index = gameContext.stageEntryIndex();
    if (index != null) {
      return index.lookup(stage).randomSectors();
    }
    String sql = "SELECT RandomSector_Enable FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1";
    try (Connection connection = gameContext.database().open();
        var select = connection.prepareStatement(sql)) {
      select.setString(1, stage);
      try (var rows = select.executeQuery()) {
        return rows.next() && Boolean.parseBoolean(rows.getString(1));
      }
    } catch (SQLException failure) {
      log.warn("[dungeon-entry] random-sector check failed for {}: {}", stage, failure.getMessage());
      return true;
    }
  }

  private static int resolveChaosTowerDifficulty(
      GameContext gameContext, int characterId, int requested) {
    try {
      var resources = java.nio.file.Path.of(gameContext.config().effectiveResourceRoot());
      var plan = org.jfzr.combat.ChaosTower.plan(resources);
      return org.jfzr.combat.ChaosTowerPlanFiles.resolveAuthorizedDifficulty(
          gameContext.database(), plan, characterId, requested);
    } catch (IllegalArgumentException | IllegalStateException failure) {
      log.warn("[dungeon-entry] chaos tower difficulty resolution failed char={} requested={}: {}",
          characterId, requested, failure.getMessage());
      return -1;
    }
  }

  private static boolean hasEntry(
      GameContext gameContext, String stage, int characterId, int difficulty) {
    if (!org.jfzr.combat.ChaosTower.ID.equals(stage)) {
      return hasUsableEntry(gameContext, stage);
    }
    var resources = java.nio.file.Path.of(gameContext.config().effectiveResourceRoot());
    var plan = org.jfzr.combat.ChaosTower.plan(resources);
    int resolved = org.jfzr.combat.ChaosTowerPlanFiles.resolveAuthorizedDifficulty(
        gameContext.database(), plan, characterId, difficulty);
    return resolved > 0 && plan.floors().containsKey(resolved);
  }

  private static boolean hasUsableEntry(GameContext game, String stage) {
    try (Connection connection = game.database().open()) {
      var catalog = game.stageInfos();
      var sectors = catalog.sectors(stage);
      if (sectors.isEmpty()) {
        return false;
      }
      for (String sector : sectors) {
        if (!StageSegmentSynthesizer.canSynthesize(connection, catalog, stage, sector)) {
          log.info("[dungeon-entry] stage {} sector {} has no PopInfo content", stage, sector);
          return false;
        }
      }
      log.info("[dungeon-entry] stage {} will synthesize entry from its own PopInfo content", stage);
      return true;
    } catch (Exception failure) {
      log.warn("[dungeon-entry] synthesize check failed for {}: {}", stage, failure.getMessage());
      return false;
    }
  }

  private static boolean inRange(String range, int level) {
    if (range == null || range.isBlank()) {
      return true;
    }
    String text = range.trim();
    if (!text.startsWith("(") || !text.endsWith(")")) {
      return false;
    }
    String[] bounds = text.substring(1, text.length() - 1).split(",");
    try {
      return bounds.length == 2 && level >= Integer.parseInt(bounds[0].trim())
          && level <= Integer.parseInt(bounds[1].trim());
    } catch (NumberFormatException invalidRange) {
      return false;
    }
  }
}
