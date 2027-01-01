// 【模块职责】读取已校验的技能体，核实已学等级、施法窗口与 MP。
// 【上游入口与下游输出】由房间传入去除一次校验尾帧的 0xA99E 正文；返回本次施法是否生效。
// 【线程模型与不变量】每个战斗角色独有冷却表，拒绝无归属和不完整的请求，拒绝过程不得扣蓝。
// 【安全修改指南（供人类与轻量 AI 阅读）】改协议时先跑 ZenithCastBoundaryRegression、Phase8PlayabilityRegression 和双向 TCP 施法复验。
package org.jfzr.combat;

import java.nio.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/** Immutable definitions are shared; cooldowns, MP and the finite contact budget are not. */
public final class SkillCast {
  public record Definition(
      String id, int max, int hits, double rate, double growth, double mp, double cooldown,
      String element, String physical, String ownerClassType, Set<String> usableClassTypes,
      int minLevelToLearn, int learnInterval, double consumeHp, double consumeExGauge) {
    public Definition {
      ownerClassType = ownerClassType == null ? "" : ownerClassType;
      usableClassTypes = usableClassTypes == null ? Set.of() : Set.copyOf(usableClassTypes);
    }

    public Definition(
        String id, int max, int hits, double rate, double growth, double mp, double cooldown,
        String element, String physical, String ownerClassType, Set<String> usableClassTypes,
        int minLevelToLearn, int learnInterval) {
      this(id, max, hits, rate, growth, mp, cooldown, element, physical,
          ownerClassType, usableClassTypes, minLevelToLearn, learnInterval, 0.0, 0.0);
    }

    public Definition(
        String id, int max, int hits, double rate, double growth, double mp, double cooldown,
        String element, String physical) {
      this(id, max, hits, rate, growth, mp, cooldown, element, physical, "", Set.of(), 0, 0, 0.0, 0.0);
    }

    /** 与正常施放提交共用的原定义冷却；不虚构角色 CDR 通道。 */
    public long ordinaryCooldownNanos() {
      return (long)Math.ceil(cooldown * 1e9);
    }

    public long cooldownMillis() {
      return Math.max(0L, (long) Math.ceil(cooldown * 1000.0));
    }

    public boolean hasClassConstraint() {
      return !ownerClassType.isBlank() || !usableClassTypes.isEmpty();
    }

    public boolean permitsClass(String classId) {
      if (!hasClassConstraint()) {
        return true;
      }
      if (classId == null || classId.isBlank()) {
        return false;
      }
      return classId.equals(ownerClassType) || usableClassTypes.contains(classId);
    }

    public long requiredCharacterLevel(int learnedLevel) {
      return minLevelToLearn + (learnedLevel - 1L) * learnInterval;
    }

    public double rateAt(int level) {
      if (level < 1 || level > max) {
        throw new IllegalArgumentException("skill level");
      }
      return (rate + (level - 1) * growth) / 100;
    }
  }

  public record Contact(
      double rate, String element, String physical, String skillId, long castId, int segment) {
    public Contact(double rate, String element, String physical) {
      this(rate, element, physical, "", 0, 0);
    }
  }

  static final long MIN_MULTI_HIT_PULSE_NANOS = 50_000_000L;
  static final long GLOBAL_COOLDOWN_NANOS = 150_000_000L;
  static final long MAX_GLOBAL_LOCK_NANOS = 500_000_000L;
  public static final double DEFAULT_EX_GAUGE_COST = 100.0;
  public static final double MAX_EX_GAUGE = 1000.0;
  public static final double EX_GAUGE_PER_HIT = 10.0;
  public static final double MIN_REMAINING_HP = 1.0;
  private static final double DEFAULT_MP_REGEN_FULL_SECONDS = 60.0;
  private static final long MAX_HYDRATED_COOLDOWN_MS = 365L * 24L * 60L * 60L * 1000L;
  private static final String MP_REGEN_SECONDS_PROP = "jfzr.skill.mpRegenFullSeconds";
  private static final Set<Database> INITIALIZED_DATABASES =
      Collections.newSetFromMap(new WeakHashMap<>());

  private static final String CREATE_COOLDOWN_TABLE_SQL = """
      CREATE TABLE IF NOT EXISTS character_skill_cooldown (
          character_id INTEGER NOT NULL,
          skill_id TEXT NOT NULL,
          expires_ms INTEGER NOT NULL,
          PRIMARY KEY (character_id, skill_id)
      )
      """;

  private static final String CREATE_MP_TABLE_SQL = """
      CREATE TABLE IF NOT EXISTS character_combat_mp (
          character_id INTEGER PRIMARY KEY,
          mp REAL NOT NULL,
          max_mp REAL NOT NULL,
          updated_ms INTEGER NOT NULL
      )
      """;

  private static final String SELECT_ACTIVE_COOLDOWNS_SQL =
      "SELECT skill_id, expires_ms FROM character_skill_cooldown WHERE character_id=? AND expires_ms > ?";
  private static final String UPSERT_COOLDOWN_SQL =
      "INSERT INTO character_skill_cooldown(character_id, skill_id, expires_ms) VALUES(?,?,?) "
          + "ON CONFLICT(character_id, skill_id) DO UPDATE SET expires_ms=excluded.expires_ms";
  private static final String DELETE_EXPIRED_COOLDOWNS_SQL =
      "DELETE FROM character_skill_cooldown WHERE character_id=? AND expires_ms <= ?";
  private static final String SELECT_COMBAT_MP_SQL =
      "SELECT mp, max_mp, updated_ms FROM character_combat_mp WHERE character_id=?";
  private static final String UPSERT_COMBAT_MP_SQL =
      "INSERT INTO character_combat_mp(character_id, mp, max_mp, updated_ms) VALUES(?,?,?,?) "
          + "ON CONFLICT(character_id) DO UPDATE SET mp=excluded.mp, max_mp=excluded.max_mp, "
          + "updated_ms=excluded.updated_ms";

  private long castSequence;
  private final Map<String, Long> ready = new HashMap<>();
  private int hydratedCooldownOwner;
  private long globalReadyUntil;
  private double lastMp = Double.NaN;
  private int manaOwner;
  private double exGauge;
  private int exGaugeOwner;
  private boolean activeCastConsumedEx;
  private long exContactsTaken;
  // No flag on a client packet supplies this binding: only a learned, paid cast sets the serial.
  private int castingSerial;
  private PracticeResetGate practice;
  private PracticeDoubleSlash.Plan practicePlan;
  private Session practiceOwner;
  private String practiceRun;
  private long practiceStart;
  private List<Contact> contacts = List.of();
  private int next;
  private long until;
  private long nextEligible;
  private long pulse;
  private long lastCooldownMs;
  private boolean gmPracticeInfiniteSkill;
  private boolean gmPracticeIgnoreCooldown;

  private static final String LEARNED_SKILL_BASE_SQL = """
      SELECT skill.level, role.level
      FROM character_skill skill
      JOIN game_character role ON role.id=skill.character_id
      JOIN account a ON a.id=role.account_id
      WHERE role.id=? AND a.id=? AND a.login=? AND role.delete_at IS NULL AND skill.skill_id=?
      """;

  private static final String LEARNED_SKILL_CLASS_SQL = """
      SELECT skill.level, role.level, ci.Id
      FROM character_skill skill
      JOIN game_character role ON role.id=skill.character_id
      JOIN account a ON a.id=role.account_id
      JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=role.class_id
      WHERE role.id=? AND a.id=? AND a.login=? AND role.delete_at IS NULL AND skill.skill_id=?
      """;

  private record Learned(
      int level, NativeLaunchClock clock, PracticeDoubleSlash.Plan practice,
      boolean baseLaunch, boolean untrustedLegacy) {}

  public void clearWindow() {
    contacts = List.of();
    practicePlan = null;
    practiceOwner = null;
    practiceRun = null;
    activeCastConsumedEx = false;
    next = 0;
    until = 0;
    nextEligible = 0;
    pulse = 0;
  }

  public void reset() {
    practice = null;
    castingSerial = 0;
    lastCooldownMs = 0L;
    globalReadyUntil = 0L;
    hydratedCooldownOwner = 0;
    lastMp = Double.NaN;
    manaOwner = 0;
    exGauge = 0.0;
    exGaugeOwner = 0;
    exContactsTaken = 0L;
    gmPracticeInfiniteSkill = false;
    gmPracticeIgnoreCooldown = false;
    ready.clear();
    clearWindow();
  }

  public void setGmPracticeFlags(boolean infiniteSkill, boolean ignoreCooldown) {
    this.gmPracticeInfiniteSkill = infiniteSkill;
    this.gmPracticeIgnoreCooldown = ignoreCooldown;
  }

  public boolean isGmPracticeInfiniteSkill() {
    return gmPracticeInfiniteSkill;
  }

  public boolean isGmPracticeIgnoreCooldown() {
    return gmPracticeIgnoreCooldown;
  }

  public double exGauge(int characterId) {
    return characterId > 0 && exGaugeOwner == characterId ? exGauge : 0.0;
  }

  public double chargeExGauge(int characterId, double delta) {
    if (characterId <= 0 || !Double.isFinite(delta) || delta <= 0.0) {
      return exGauge(characterId);
    }
    syncExGaugeOwner(characterId);
    exGauge = Math.min(MAX_EX_GAUGE, exGauge + delta);
    return exGauge;
  }

  public double recordAuthoritativeHits(int characterId, int nonExHitCount) {
    if (nonExHitCount <= 0) {
      return exGauge(characterId);
    }
    return chargeExGauge(characterId, nonExHitCount * EX_GAUGE_PER_HIT);
  }

  public long exContactsTaken() {
    return exContactsTaken;
  }

  private void syncExGaugeOwner(int characterId) {
    if (exGaugeOwner != characterId) {
      exGauge = 0.0;
      exGaugeOwner = characterId;
    }
  }

  public long lastCooldownMillis() {
    return lastCooldownMs;
  }

  public static long cooldownMillis(Path root, int skillHash) {
    return RegisteredSkillCatalog.cooldownMillis(root, skillHash);
  }

  public static long mpCost(Path root, int skillHash) {
    return RegisteredSkillCatalog.mpCost(root, skillHash);
  }

  public static long mpCost(Path root, int skillHash, double maxMp) {
    return RegisteredSkillCatalog.mpCost(root, skillHash, maxMp);
  }

  public void bindPractice(Database database, Path root, Session owner) {
    practice = new PracticeResetGate(database, root, owner);
  }

  /** The practice command must not change contacts, contact deadlines, cast IDs, HP or MP. */
  public boolean resetPracticeCooldowns(Database db, Session actor) {
    if (practice == null || actor == null || actor.characterId() != manaOwner
        || actor.playerSerial() != castingSerial || ready.isEmpty() || !practice.permits(db, actor)) {
      return false;
    }
    ready.clear();
    return true;
  }

  public boolean permitsPractice(Database db, Session actor) {
    return practice != null && practice.permits(db, actor);
  }

  public boolean reduceCooldowns(long reduceNanos) {
    if (reduceNanos <= 0L) {
      ready.clear();
      globalReadyUntil = 0L;
      return true;
    }
    long now = System.nanoTime();
    ready.entrySet().removeIf(entry -> (entry.getValue() - reduceNanos) - now <= 0L);
    ready.replaceAll((skillId, deadline) -> deadline - reduceNanos);
    if (globalReadyUntil != 0L && (globalReadyUntil - reduceNanos) - now <= 0L) {
      globalReadyUntil = 0L;
    } else if (globalReadyUntil != 0L) {
      globalReadyUntil -= reduceNanos;
    }
    return true;
  }

  public void syncAuthoritativeMp(Session actor, double newMp) {
    if (actor == null || !Double.isFinite(newMp)) {
      return;
    }
    manaOwner = actor.characterId();
    lastMp = newMp;
    actor.combatPlayerMp(newMp);
  }

  public Contact take(long now) {
    if (practicePlan != null) {
      return takePractice(now);
    }
    if (next >= contacts.size() || now - until >= 0 || pulse > 0 && now - nextEligible < 0) {
      return null;
    }
    if (pulse > 0) {
      nextEligible = now + pulse;
    }
    Contact contact = contacts.get(next++);
    if (activeCastConsumedEx) {
      exContactsTaken++;
    }
    return contact;
  }

  private Contact takePractice(long now) {
    if (next >= contacts.size() || !PracticeDoubleSlash.current(practiceOwner)
        || practiceOwner.playerSerial() != castingSerial
        || !Objects.equals(practiceRun, practiceOwner.dungeonRunId())) {
      return null;
    }
    int chosen = practicePlan.eligible(next, now - practiceStart);
    if (chosen < 0) {
      return null;
    }
    next = chosen + 1;
    Contact contact = contacts.get(chosen);
    if (activeCastConsumedEx) {
      exContactsTaken++;
    }
    return contact;
  }

  static Map<Integer, Definition> load(Path root) {
    return RegisteredSkillCatalog.load(root);
  }

  private static boolean reject(String reason) {
    if (Boolean.getBoolean("jfzr.castDiagnostics")) {
      org.slf4j.LoggerFactory.getLogger(SkillCast.class).info("Skill request declined: {}", reason);
    }
    return false;
  }

  /**
   * Native writer (0x014a3e80): SkillHash(i32), Param(map<wstring,wstring>),
   * SelectedSkillTabIndex(i16), MaxDt(f32). Parses non-empty Param maps (AoE/targeted skills) and
   * Skill Tab 0..3 while still ignoring client MaxDt & numerical Params.
   */
  static Integer read(byte[] body) {
    // Kept only for the direct Phase 8 decoder fixture, never for production ingress.
    return read(body, true);
  }

  static Integer readPayload(byte[] body) {
    return read(body, false);
  }

  private static Integer read(byte[] body, boolean includeFixtureTrailer) {
    if (body == null || body.length < 18 || body.length > 2048) {
      return null;
    }

    try {
      var packetReader = new PacketReader(body);
      int id = (int) packetReader.u32();
      if (packetReader.u16() != OpcodeHash.hash16("Param")
          || packetReader.u16() != OpcodeHash.hash16("associative_array")) {
        return null;
      }

      long count = packetReader.u32();
      if (count > 16 || count * 4 > packetReader.remaining()) {
        return null;
      }

      for (int i = 0; i < count; i++) {
        QuestCodec.readString(packetReader);
        QuestCodec.readString(packetReader);
      }
      int skillTab = packetReader.u16();
      if (skillTab > 3) {
        return null;
      }

      float maxDt = Float.intBitsToFloat((int) packetReader.u32());
      if (!Float.isFinite(maxDt)) {
        return null;
      }

      int rem = packetReader.remaining();
      if (rem == 0) {
        return id;
      }

      if (includeFixtureTrailer && rem == 3) {
        packetReader.u8();
        if (packetReader.u16() == 0x55aa) {
          return id;
        }
      }
      return null;
    } catch (IndexOutOfBoundsException | IllegalArgumentException ex) {
      return null;
    }
  }

  private static String named(String namedKey) {
    return namedKey.isBlank()
        ? ""
        : namedKey.substring(0, 1) + namedKey.substring(1).toLowerCase(Locale.ROOT);
  }

  public boolean start(Database db, Path root, Session clientSession, byte[] body, long now) {
    return start(db, root, clientSession, body, now, null);
  }

  private static boolean hasLivingHp(double hp) {
    return Double.isFinite(hp) && (hp > 0.0 || hp == -1.0);
  }

  public boolean start(Database db, Path root, Session clientSession, byte[] body, long now,
      NativeLaunchBook launches) {
    if (clientSession == null
        || clientSession.villageEntry()
        || clientSession.characterId() <= 0
        || clientSession.playerSerial() == 0
        || !hasLivingHp(clientSession.combatPlayerHp())) {
      return reject("dead or unbound actor");
    }

    Integer hash = readPayload(body);
    if (launches != null && launches.practiceRequested(db, root, clientSession, hash)) {
      return startPractice(db, clientSession, launches.practiceDoubleSlash(), now);
    }
    Definition definition = hash == null ? null : load(root).get(hash);
    if (definition == null) {
      return reject("unknown skill or unsupported wire shape");
    }
    if (globalCoolingDown(now)) {
      return reject("global cooldown");
    }
    boolean practiceRoom = isPracticeRoom(db, clientSession);
    boolean bypassCooldown = practiceRoom && (gmPracticeIgnoreCooldown || gmPracticeInfiniteSkill);
    if (!practiceRoom) {
      hydratePersistedCooldowns(db, clientSession.characterId(), now);
    }
    if (!bypassCooldown && coolingDown(definition, now)) {
      return reject("cooldown");
    }
    List<Double> projectile = new ArrayList<>(
        RegisteredProjectileCatalog.rates(root).getOrDefault(definition.id, List.of()));
    boolean untrusted = RegisteredProjectileCatalog.isUntrusted(root, definition.id);
    Learned learned = readLearnedSkill(db, clientSession, definition, projectile, root, launches);
    if (learned == null) {
      return false;
    }
    return openCastWindow(
        db, clientSession, definition, projectile, learned,
        (untrusted || learned.untrustedLegacy()) && !learned.baseLaunch(),
        !practiceRoom, practiceRoom, now);
  }

  private boolean globalCoolingDown(long now) {
    return globalReadyUntil != 0L && now - globalReadyUntil < 0;
  }

  private boolean coolingDown(Definition definition, long now) {
    Long release = ready.get(definition.id);
    if (release == null) {
      return false;
    }
    long remNanos = release - now;
    if (remNanos <= 0L) {
      return false;
    }
    long maxNanos = definition.ordinaryCooldownNanos();
    if (remNanos > maxNanos) {
      ready.put(definition.id, now + maxNanos);
      return maxNanos > 0L;
    }
    return true;
  }

  private boolean isPracticeRoom(Database db, Session actor) {
    return practice != null && actor != null && practice.permits(db, actor);
  }

  private static void ensureSchema(Database db, Connection connection) throws SQLException {
    if (db == null || db.isReadOnlySnapshot()) {
      return;
    }
    synchronized (INITIALIZED_DATABASES) {
      if (INITIALIZED_DATABASES.contains(db)) {
        return;
      }
    }
    try (Statement st = connection.createStatement()) {
      st.execute(CREATE_COOLDOWN_TABLE_SQL);
      st.execute(CREATE_MP_TABLE_SQL);
    }
    synchronized (INITIALIZED_DATABASES) {
      INITIALIZED_DATABASES.add(db);
    }
  }

  private void hydratePersistedCooldowns(Database db, int characterId, long now) {
    if (hydratedCooldownOwner == characterId) {
      return;
    }
    ready.clear();
    hydratedCooldownOwner = characterId;
    if (db == null) {
      return;
    }
    long nowWallMs = System.currentTimeMillis();
    try (Connection connection = db.open()) {
      ensureSchema(db, connection);
      try (PreparedStatement query = connection.prepareStatement(SELECT_ACTIVE_COOLDOWNS_SQL)) {
        query.setInt(1, characterId);
        query.setLong(2, nowWallMs);
        try (ResultSet rows = query.executeQuery()) {
          while (rows.next()) {
            long remMs = Math.min(rows.getLong(2) - nowWallMs, MAX_HYDRATED_COOLDOWN_MS);
            if (remMs > 0L) {
              ready.put(rows.getString(1), now + remMs * 1_000_000L);
            }
          }
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot hydrate persisted skill cooldowns", failure);
    }
  }

  private static double mpRegenFullSeconds() {
    String raw = System.getProperty(MP_REGEN_SECONDS_PROP);
    if (raw == null || raw.isBlank()) {
      return DEFAULT_MP_REGEN_FULL_SECONDS;
    }
    try {
      double parsed = Double.parseDouble(raw.trim());
      return Double.isFinite(parsed) && parsed > 0.0 ? parsed : DEFAULT_MP_REGEN_FULL_SECONDS;
    } catch (NumberFormatException ignored) {
      return DEFAULT_MP_REGEN_FULL_SECONDS;
    }
  }

  private static double restorePersistedMp(Database db, int characterId, double maximum) {
    if (db == null) {
      return maximum;
    }
    long nowWallMs = System.currentTimeMillis();
    try (Connection connection = db.open()) {
      ensureSchema(db, connection);
      try (PreparedStatement query = connection.prepareStatement(SELECT_COMBAT_MP_SQL)) {
        query.setInt(1, characterId);
        try (ResultSet rows = query.executeQuery()) {
          if (!rows.next()) {
            return maximum;
          }
          double savedMp = rows.getDouble(1);
          long updatedMs = rows.getLong(3);
          double baseMp = Double.isFinite(savedMp) ? Math.max(0.0, savedMp) : 0.0;
          double elapsedSec = Math.max(0.0, (nowWallMs - updatedMs) / 1000.0);
          double ratePerSec = Math.max(1.0, maximum / mpRegenFullSeconds());
          return Math.clamp(baseMp + elapsedSec * ratePerSec, 0.0, maximum);
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot restore persisted combat MP", failure);
    }
  }

  private static void persistCastState(
      Database db, int characterId, Definition definition, double mpAfter, double maxMp) {
    if (db == null || db.isReadOnlySnapshot()) {
      return;
    }
    long nowWallMs = System.currentTimeMillis();
    long cooldownMs = definition.cooldownMillis();
    try (Connection connection = db.open()) {
      ensureSchema(db, connection);
      commitPersistedState(connection, characterId, definition.id, cooldownMs, mpAfter, maxMp, nowWallMs);
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot persist skill cooldown and MP snapshot", failure);
    }
  }

  private static void commitPersistedState(
      Connection connection, int characterId, String skillId, long cooldownMs,
      double mpAfter, double maxMp, long nowWallMs) throws SQLException {
    try (Statement tx = connection.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        writePersistedRows(connection, characterId, skillId, cooldownMs, mpAfter, maxMp, nowWallMs);
        tx.execute("COMMIT");
      } catch (SQLException | RuntimeException failure) {
        try {
          tx.execute("ROLLBACK");
        } catch (SQLException rollback) {
          failure.addSuppressed(rollback);
        }
        throw failure;
      }
    }
  }

  private static void writePersistedRows(
      Connection connection, int characterId, String skillId, long cooldownMs,
      double mpAfter, double maxMp, long nowWallMs) throws SQLException {
    try (PreparedStatement purge = connection.prepareStatement(DELETE_EXPIRED_COOLDOWNS_SQL)) {
      purge.setInt(1, characterId);
      purge.setLong(2, nowWallMs);
      purge.executeUpdate();
    }
    if (cooldownMs > 0L) {
      try (PreparedStatement upsertCd = connection.prepareStatement(UPSERT_COOLDOWN_SQL)) {
        upsertCd.setInt(1, characterId);
        upsertCd.setString(2, skillId);
        upsertCd.setLong(3, Math.addExact(nowWallMs, cooldownMs));
        upsertCd.executeUpdate();
      }
    }
    try (PreparedStatement upsertMp = connection.prepareStatement(UPSERT_COMBAT_MP_SQL)) {
      upsertMp.setInt(1, characterId);
      upsertMp.setDouble(2, mpAfter);
      upsertMp.setDouble(3, maxMp);
      upsertMp.setLong(4, nowWallMs);
      upsertMp.executeUpdate();
    }
  }

  private boolean startPractice(
      Database db, Session actor, PracticeDoubleSlash.Verified source, long now) {
    if (source == null) {
      return reject("unverified original practice timeline");
    }
    if (globalCoolingDown(now)) {
      return reject("global cooldown");
    }
    if (!gmPracticeIgnoreCooldown && !gmPracticeInfiniteSkill && coolingDown(source.definition(), now)) {
      return reject("cooldown");
    }
    if (!db.solo().enabled() || actor.actorStatusValues().getOrDefault("AttackSpeed", Double.NaN) != 1.0
        || !readPracticeSkill(db, actor) || !PracticeDoubleSlash.current(actor)) {
      return reject("unverified ordinary practice owner or skill");
    }
    var plan = source.plan();
    return openCastWindow(
        db, actor, source.definition(), plan.rates(),
        new Learned(1, null, plan, false, false), false, false, true, now);
  }

  private static boolean readPracticeSkill(Database db, Session actor) {
    String sql = """
        SELECT skill.level FROM character_skill skill
        JOIN game_character role ON role.id=skill.character_id JOIN account a ON a.id=role.account_id
        JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=role.class_id
        WHERE role.id=? AND a.id=? AND a.login=? AND role.delete_at IS NULL
          AND ci.Id='F_WARRIOR' AND skill.skill_id=?
        """;
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setLong(1, actor.characterId());
      query.setLong(2, actor.accountId());
      query.setString(3, actor.account());
      query.setString(4, PracticeDoubleSlash.SKILL);
      try (var rows = query.executeQuery()) {
        return rows.next() && rows.getInt(1) == 1 && !rows.next();
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot read verified practice skill ownership", failure);
    }
  }

  public record PaidPractice(long castId, long startNanos, long endNanos) {}

  public PaidPractice paidPractice(Session actor) {
    if (practicePlan == null || actor != practiceOwner || !PracticeDoubleSlash.current(actor)
        || actor.playerSerial() != castingSerial || !Objects.equals(practiceRun, actor.dungeonRunId())) {
      return null;
    }
    if (!hasLivingHp(actor.combatPlayerHp())) {
      return null;
    }
    var second = practicePlan.segments().getLast();
    return new PaidPractice(contacts.getFirst().castId(), practiceStart + second.start(),
        practiceStart + second.end());
  }

  /** Only read following a successful start; this never consumes the first contact. */
  public Contact paidContact() {
    if (contacts.isEmpty()) {
      return null;
    }
    return contacts.getFirst();
  }

  private static int readVerifiedSkillLevel(
      Connection connection, Session clientSession, Definition definition) throws SQLException {
    String account = clientSession.account();
    if (clientSession.accountId() <= 0 || account == null || account.isBlank()) {
      reject("unbound account");
      return -1;
    }
    boolean checkClass = definition.hasClassConstraint();
    String sql = checkClass ? LEARNED_SKILL_CLASS_SQL : LEARNED_SKILL_BASE_SQL;
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, clientSession.characterId());
      query.setLong(2, clientSession.accountId());
      query.setString(3, account);
      query.setString(4, definition.id);
      try (ResultSet rs = query.executeQuery()) {
        if (!rs.next()) {
          reject("not learned or ineligible character");
          return -1;
        }
        int lv = rs.getInt(1);
        int charLevel = rs.getInt(2);
        String classId = checkClass ? rs.getString(3) : "";
        if (rs.next() || lv < 1 || lv > definition.max) {
          reject("not learned or invalid learned level");
          return -1;
        }
        if (!definition.permitsClass(classId) || charLevel < definition.requiredCharacterLevel(lv)) {
          reject("class or level prerequisite not met");
          return -1;
        }
        return lv;
      }
    }
  }

  private static Learned readLearnedSkill(
      Database db, Session clientSession, Definition definition, List<Double> projectile,
      Path root, NativeLaunchBook launches) {
    int lv;
    NativeLaunchClock clock = null;
    boolean baseLaunch = false;
    boolean untrustedLegacy = false;
    try (Connection connection = db.open()) {
      lv = readVerifiedSkillLevel(connection, clientSession, definition);
      if (lv < 1) {
        return null;
      }
      if (projectile.isEmpty()) {
        var status = RegisteredProjectileCatalog.appendLegacyRates(connection, definition.id, projectile);
        if (status == RegisteredProjectileCatalog.LegacyRatesStatus.MISSING) {
          reject("missing legacy projectile definitions");
          return null;
        }
        untrustedLegacy = status == RegisteredProjectileCatalog.LegacyRatesStatus.UNTRUSTED;
      }
      if (launches != null
          && launches.useBase(db, root, connection, clientSession, definition, lv, projectile)) {
        // The named direct shot is neutral. Leave the base skill's per-contact rate untouched.
        projectile.clear();
        clock = launches.unitClock(definition.id, clientSession);
        baseLaunch = true;
      }

    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot read learned skill", sqlFailure);
    }
    return new Learned(lv, clock, null, baseLaunch, untrustedLegacy);
  }

  private void setTiming(long now, int count, NativeLaunchClock clock) {
    if (clock == null) {
      until = now + (long) (Math.clamp(count * .3 + .5, .8, 6) * 1e9);
      nextEligible = now;
      pulse = count > 1 ? MIN_MULTI_HIT_PULSE_NANOS : 0;
      return;
    }
    nextEligible = now + clock.first();
    pulse = clock.period();
    until = now + clock.end();
  }

  private static double fallbackRateScale(
      Definition definition, List<Double> projectile, boolean untrustedFallback) {
    if (projectile.isEmpty() && !untrustedFallback) {
      return 1d;
    }
    org.slf4j.LoggerFactory.getLogger(SkillCast.class).warn(
        "Invalid or untrusted projectile rates for {} (hits={}, entries={}, untrusted={});"
            + " splitting base rate evenly",
        definition.id, definition.hits, projectile.size(), untrustedFallback);
    return 1d / definition.hits;
  }

  private static double requiredExGauge(Definition definition) {
    if (definition.consumeExGauge > 0.0) {
      return definition.consumeExGauge;
    }
    if ("EX".equals(P6SkillTags.forSkill(definition.id))) {
      return DEFAULT_EX_GAUGE_COST;
    }
    return 0.0;
  }

  private static double resolveHpCost(Session clientSession, Definition definition, double hpBefore) {
    if (definition.consumeHp <= 0.0) {
      return 0.0;
    }
    double maxHp = clientSession.actorStatusValues().getOrDefault("MaxHp", 0d);
    if ((definition.consumeHp <= 1.0 || hpBefore == -1.0) && (!Double.isFinite(maxHp) || maxHp <= 0.0)) {
      reject("missing authoritative MaxHp");
      return Double.NaN;
    }
    double effectiveHp = hpBefore == -1.0 ? maxHp : hpBefore;
    double hpCost = Math.ceil(
        definition.consumeHp <= 1.0 ? definition.consumeHp * maxHp : definition.consumeHp);
    if (!Double.isFinite(effectiveHp) || effectiveHp <= 0.0 || effectiveHp - hpCost < MIN_REMAINING_HP) {
      reject("insufficient HP " + effectiveHp + " - " + hpCost);
      return Double.NaN;
    }
    return hpCost;
  }

  private boolean openCastWindow(
      Database db, Session clientSession, Definition definition, List<Double> projectile,
      Learned learned, boolean untrustedFallback, boolean persistState,
      boolean practiceRoom, long now) {
    int lv = learned.level();
    boolean waiveMp = practiceRoom && gmPracticeInfiniteSkill;
    boolean bypassCooldown = practiceRoom && (gmPracticeIgnoreCooldown || gmPracticeInfiniteSkill);
    double total = definition.rateAt(lv),
        mp = clientSession.combatPlayerMp(),
        maximum = clientSession.actorStatusValues().getOrDefault("MaxMp", 0d);
    if (!Double.isFinite(maximum) || maximum <= 0 || !Double.isFinite(mp)) {
      return reject("missing authoritative MaxMp");
    }

    // A negative value is Session's uninitialized sentinel, not an empty mana pool.
    // Do not refill on an identity reprint/sector reload: retain the last observed debit.
    if (manaOwner != clientSession.characterId()) {
      lastMp = Double.NaN;
      manaOwner = clientSession.characterId();
    }
    if (mp < 0) {
      if (Double.isNaN(lastMp)) {
        mp = persistState ? restorePersistedMp(db, clientSession.characterId(), maximum) : maximum;
        lastMp = mp;
        clientSession.combatPlayerMp(mp);
      } else {
        mp = lastMp;
      }
    }

    mp = Math.clamp(mp, 0d, maximum);
    double cost = 0.0;
    if (!waiveMp) {
      double rawCost = definition.mp <= 1 ? definition.mp * maximum : definition.mp;
      cost = Math.ceil(rawCost);
    }
    if (cost > mp) {
      return reject("insufficient MP " + mp + " < " + cost);
    }

    syncExGaugeOwner(clientSession.characterId());
    double exCost = requiredExGauge(definition);
    if (exCost > 0.0 && exGauge < exCost) {
      return reject("insufficient EX gauge " + exGauge + " < " + exCost);
    }

    double hpBefore = clientSession.combatPlayerHp();
    double hpCost = resolveHpCost(clientSession, definition, hpBefore);
    if (Double.isNaN(hpCost)) {
      return false;
    }

    castingSerial = clientSession.playerSerial();
    long acceptedCast = ++castSequence;
    var parts = new ArrayList<Contact>();
    boolean mapped =
        !untrustedFallback
            && projectile.size() == definition.hits
            && projectile.stream().allMatch(RegisteredProjectileCatalog::isValidRate);
    double fallbackScale = mapped ? 1d : fallbackRateScale(definition, projectile, untrustedFallback);
    // Skill rates are per segment in SDB; 75% and 125% projectiles retain their native relative
    // power.
    for (int i = 0; i < definition.hits; i++) {
      double scale = mapped ? projectile.get(i) / 100 : fallbackScale;
      parts.add(
          new Contact(
              total * scale,
              named(definition.element),
              named(definition.physical),
              definition.id,
              acceptedCast,
              i));
    }

    lastMp = mp - cost;
    clientSession.combatPlayerMp(lastMp);
    if (exCost > 0.0) {
      exGauge = Math.max(0.0, exGauge - exCost);
    }
    if (hpCost > 0.0) {
      double effectiveHp = hpBefore == -1.0
          ? clientSession.actorStatusValues().getOrDefault("MaxHp", 0d)
          : hpBefore;
      clientSession.combatPlayerHp(effectiveHp - hpCost);
    }
    activeCastConsumedEx = exCost > 0.0;
    contacts = List.copyOf(parts);
    next = 0;
    long cd = bypassCooldown ? 0L : definition.ordinaryCooldownNanos();
    lastCooldownMs = bypassCooldown ? 0L : definition.cooldownMillis();
    if (!bypassCooldown) {
      ready.put(definition.id, now + cd);
    }
    if (persistState && learned.practice() == null) {
      persistCastState(db, clientSession.characterId(), definition, lastMp, maximum);
    }
    setAcceptedTiming(clientSession, now, definition, learned);
    globalReadyUntil = now + globalLockNanos(learned);
    org.jfzr.practice.zenith.PracticeContacts.opened(
        clientSession, contacts, lv, now, until, cd, mp, cost, lastMp, mapped);
    return true;
  }

  private static long globalLockNanos(Learned learned) {
    long firstLaunchNanos = 0L;
    if (learned.clock() != null) {
      firstLaunchNanos = learned.clock().first();
    } else if (learned.practice() != null && !learned.practice().segments().isEmpty()) {
      firstLaunchNanos = learned.practice().segments().getFirst().start();
    }
    return Math.clamp(firstLaunchNanos, GLOBAL_COOLDOWN_NANOS, MAX_GLOBAL_LOCK_NANOS);
  }

  private void setAcceptedTiming(Session owner, long now, Definition definition, Learned learned) {
    practicePlan = learned.practice();
    practiceOwner = null;
    practiceRun = null;
    if (practicePlan == null) {
      setTiming(now, definition.hits(), learned.clock());
      return;
    }
    practiceOwner = owner;
    practiceRun = owner.dungeonRunId();
    practiceStart = now;
    until = now + practicePlan.end();
    pulse = 0;
    nextEligible = 0;
  }

}
