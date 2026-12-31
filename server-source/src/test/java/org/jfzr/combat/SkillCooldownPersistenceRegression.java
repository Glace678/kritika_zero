// 【模块职责】验证 SkillCast 跨房间技能冷却与 MP 快照 SQLite 持久化及练习房隔离契约。
// 【上游入口与下游输出】构造临时 SQLite 与技能/练习房夹具，调用 SkillCast.start 与 resetPracticeCooldowns 核验场景 A-D。
// 【线程模型与不变量】独立 JVM 临时库，不接触真实存档或网络；每次场景后清理临时目录与系统属性。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 SkillCast 持久化或时钟钳位逻辑后必跑本回归与 ZenithCastBoundaryRegression。
package org.jfzr.combat;

import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class SkillCooldownPersistenceRegression {
  private static final String HEAVY_SKILL = "HeavyBurst";
  private static final String QUICK_SKILL = "QuickJab";
  private static final String PRACTICE_STAGE = "PracticeRoom01";
  private static final String SKILL_LIST =
      "<allm><SkillList type='array'><item type='resource' value='/Database/Skill/Use.xml'/>"
          + "</SkillList></allm>";
  private static final String PROJECTILE_LIST =
      "<allm><ProjectileList type='array'><item type='resource' value='/Database/Projectile/Use.xml'/>"
          + "</ProjectileList></allm>";
  private static final String PROJECTILE_XML = """
      <allm>
        <item type='Example::Projectile'><Id value='HeavyBurstHit'/>
          <SkillIds value='HeavyBurst'/><AttackPowerRate value='100'/></item>
        <item type='Example::Projectile'><Id value='QuickJabHit'/>
          <SkillIds value='QuickJab'/><AttackPowerRate value='100'/></item>
      </allm>
      """;
  private static final String SKILL_XML = """
      <allm><Skills>
        <item>
          <Id value='HeavyBurst'/><SkillType value='ACTIVE'/>
          <SkillDetailInfo>
            <AttackNum value='1'/><MaxLevel value='5'/>
            <AttackPowerRate value='200'/><AttackPowerRatePerLevel value='20'/>
            <ConsumeMp value='30'/><Cooldown value='5.0'/>
          </SkillDetailInfo>
        </item>
        <item>
          <Id value='QuickJab'/><SkillType value='ACTIVE'/>
          <SkillDetailInfo>
            <AttackNum value='1'/><MaxLevel value='5'/>
            <AttackPowerRate value='100'/><AttackPowerRatePerLevel value='10'/>
            <ConsumeMp value='10'/><Cooldown value='0.0'/>
          </SkillDetailInfo>
        </item>
      </Skills></allm>
      """;
  private static final String PRACTICE_STAGE_XML = """
      <allm><Stage>
        <item type='Apple::Sdb::StageInfo'>
          <Id value='PracticeRoom01'/>
          <StageType value='STAGE'/>
          <IsPractice type='bool' value='true'/>
          <Practice><Enable type='bool' value='false'/></Practice>
        </item>
      </Stage></allm>
      """;

  private SkillCooldownPersistenceRegression() {}

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }

  private static byte[] castBody(String skillId) {
    return new PacketWriter()
        .u32(ItemHash.of(skillId))
        .fieldTag("Param")
        .u16(Phase8EconomyCodec.MAP_TAG)
        .u32(0)
        .u16(0)
        .f32(0.016f)
        .toByteArray();
  }

  private static Path writeFixtureRoot(Path scratch) throws IOException {
    Path root = scratch.resolve("res");
    Path skillDir = Files.createDirectories(root.resolve("Common/Database/Skill"));
    Files.writeString(skillDir.resolveSibling("SkillList.xml"), SKILL_LIST);
    Files.writeString(skillDir.resolve("Use.xml"), SKILL_XML);
    Path projDir = Files.createDirectories(root.resolve("Common/Database/Projectile"));
    Files.writeString(projDir.resolveSibling("ProjectileList.xml"), PROJECTILE_LIST);
    Files.writeString(projDir.resolve("Use.xml"), PROJECTILE_XML);
    Path stageDir = Files.createDirectories(root.resolve("Common/Database/Stage"));
    Files.writeString(stageDir.resolve("Practice.xml"), PRACTICE_STAGE_XML);
    return root;
  }

  private static Database seedDatabase(Path scratch, SoloBalance solo) throws Exception {
    Database db = new Database(scratch.resolve("cooldown-persist.db").toString(), solo);
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)");
      st.execute("CREATE TABLE game_character("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, class_id INTEGER NOT NULL, "
          + "level INTEGER NOT NULL, delete_at TEXT)");
      st.execute("CREATE TABLE character_skill("
          + "character_id INTEGER NOT NULL, skill_id TEXT NOT NULL, level INTEGER NOT NULL)");
      st.execute("CREATE TABLE StageInfo("
          + "Id TEXT NOT NULL, StageType TEXT NOT NULL, src_file TEXT NOT NULL, "
          + "Practice_Enable TEXT, IsPractice TEXT)");
      st.execute("INSERT INTO account(id, login) VALUES (1, 'hero')");
      st.execute("INSERT INTO game_character(id, account_id, class_id, level, delete_at) VALUES "
          + "(1, 1, 1, 60, NULL), (2, 1, 1, 60, NULL)");
      st.execute("INSERT INTO character_skill(character_id, skill_id, level) VALUES "
          + "(1, 'HeavyBurst', 1), (1, 'QuickJab', 1), "
          + "(2, 'HeavyBurst', 1), (2, 'QuickJab', 1)");
      st.execute("INSERT INTO StageInfo(Id, StageType, src_file, Practice_Enable, IsPractice) VALUES "
          + "('PracticeRoom01', 'STAGE', 'Stage/Practice.xml', 'false', 'true')");
    }
    return db;
  }

  private static Session makeSession(
      EmbeddedChannel channel, int characterId, double initialMp) {
    Session session = new Session("cd-persist-" + characterId, channel, Stage.GAME);
    session.accountId(1L);
    session.account("hero");
    session.characterId(characterId);
    session.playerSerial(5000 + characterId);
    session.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 500.0));
    session.combatPlayerHp(1000.0);
    session.combatPlayerMp(initialMp);
    return session;
  }

  private static double readPersistedMp(Database db, int characterId) throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement("SELECT mp FROM character_combat_mp WHERE character_id=?")) {
      ps.setInt(1, characterId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getDouble(1) : Double.NaN;
      }
    }
  }

  private static int countRows(Database db, String table, int characterId) throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement("SELECT COUNT(*) FROM " + table + " WHERE character_id=?")) {
      ps.setInt(1, characterId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void checkScenarioAAndB(Database db, Path root, EmbeddedChannel channel)
      throws Exception {
    byte[] heavyBody = castBody(HEAVY_SKILL);
    long t0 = 10_000_000_000L;

    // Scenario A: cast in castA, recreate room (castB + fresh Session with mp=-1.0), reject recast.
    Session sessionA = makeSession(channel, 1, 500.0);
    SkillCast castA = new SkillCast();
    require(castA.start(db, root, sessionA, heavyBody, t0), "Scenario A: first cast must succeed");
    require(sessionA.combatPlayerMp() == 470.0, "Scenario A: first cast must debit 30 MP");
    require(readPersistedMp(db, 1) == 470.0, "Scenario A: persisted MP must be 470.0");

    Session sessionB = makeSession(channel, 1, -1.0);
    SkillCast castB = new SkillCast();
    require(
        !castB.start(db, root, sessionB, heavyBody, t0 + 100_000_000L),
        "Scenario A: immediate recast after room rebuild must be rejected");
    require(sessionB.combatPlayerMp() == -1.0, "Scenario A: rejected recast must not debit session MP");
    require(readPersistedMp(db, 1) == 470.0, "Scenario A: rejected recast must not debit persisted MP");

    // Scenario B1: once persisted expires_ms is in the past, rebuilt room allows recast.
    long expiredWallMs = System.currentTimeMillis() - 1000L;
    try (var conn = db.open();
        var ps = conn.prepareStatement(
            "UPDATE character_skill_cooldown SET expires_ms=? WHERE character_id=1 AND skill_id=?")) {
      ps.setLong(1, expiredWallMs);
      ps.setString(2, HEAVY_SKILL);
      ps.executeUpdate();
    }
    castB.reset();
    require(
        castB.start(db, root, sessionB, heavyBody, t0 + 200_000_000L),
        "Scenario B1: expired persisted cooldown must allow recast");

    // Scenario B2: far-future expires_ms (NTP clock rollback) must be clamped to ordinaryCooldownNanos.
    long farFutureWallMs = System.currentTimeMillis() + 3_600_000L;
    try (var conn = db.open();
        var ps = conn.prepareStatement(
            "UPDATE character_skill_cooldown SET expires_ms=? WHERE character_id=1 AND skill_id=?")) {
      ps.setLong(1, farFutureWallMs);
      ps.setString(2, HEAVY_SKILL);
      ps.executeUpdate();
    }
    SkillCast castClamped = new SkillCast();
    Session sessionClamped = makeSession(channel, 1, 500.0);
    long tClamp = 20_000_000_000L;
    SkillCast.Definition heavyDef = SkillCast.load(root).get(ItemHash.of(HEAVY_SKILL));
    long ordinaryNanos = heavyDef.ordinaryCooldownNanos();
    require(
        !castClamped.start(db, root, sessionClamped, heavyBody, tClamp),
        "Scenario B2: clamped cooldown must still block immediate cast");
    require(
        !castClamped.start(db, root, sessionClamped, heavyBody, tClamp + ordinaryNanos - 1L),
        "Scenario B2: clamped cooldown must still block 1ns before ordinaryCooldownNanos");
    require(
        castClamped.start(db, root, sessionClamped, heavyBody, tClamp + ordinaryNanos),
        "Scenario B2: clamped cooldown must release at ordinaryCooldownNanos despite 1h DB expires_ms");
  }

  private static void checkScenarioC(Database db, Path root, EmbeddedChannel channel)
      throws Exception {
    byte[] quickBody = castBody(QUICK_SKILL);
    long t0 = 30_000_000_000L;

    // Seed character 1 MP snapshot to 470.0 updated right now (just spent 30 MP).
    long nowWall = System.currentTimeMillis();
    try (var conn = db.open();
        var ps = conn.prepareStatement(
            "INSERT INTO character_combat_mp(character_id, mp, max_mp, updated_ms) VALUES(1, 470.0, 500.0, ?) "
                + "ON CONFLICT(character_id) DO UPDATE SET mp=excluded.mp, max_mp=excluded.max_mp, "
                + "updated_ms=excluded.updated_ms")) {
      ps.setLong(1, nowWall);
      ps.executeUpdate();
    }

    // Immediate room rebuild with combatPlayerMp = -1.0 must NOT refill to 500.0.
    Session freshShort = makeSession(channel, 1, -1.0);
    SkillCast castShort = new SkillCast();
    require(castShort.start(db, root, freshShort, quickBody, t0), "Scenario C: quick cast must succeed");
    double mpAfterShort = freshShort.combatPlayerMp();
    require(
        mpAfterShort >= 459.9 && mpAfterShort <= 465.0,
        "Scenario C: immediate rebuild must restore ~470 then debit 10 (not refill to 500), got "
            + mpAfterShort);

    // Future updated_ms (clock rollback) must clamp elapsedSec to 0 (no negative or huge regen).
    try (var conn = db.open();
        var ps = conn.prepareStatement(
            "UPDATE character_combat_mp SET mp=200.0, updated_ms=? WHERE character_id=1")) {
      ps.setLong(1, System.currentTimeMillis() + 60_000L);
      ps.executeUpdate();
    }
    Session freshRollback = makeSession(channel, 1, -1.0);
    SkillCast castRollback = new SkillCast();
    require(
        castRollback.start(db, root, freshRollback, quickBody, t0 + 1_000_000_000L),
        "Scenario C: rollback cast must succeed");
    require(
        Math.abs(freshRollback.combatPlayerMp() - 190.0) < 1e-6,
        "Scenario C: future updated_ms must clamp elapsedSec to 0 -> 200-10=190, got "
            + freshRollback.combatPlayerMp());

    // After resting beyond jfzr.skill.mpRegenFullSeconds, MP naturally recovers to MaxMp (500.0).
    String previousProp = System.getProperty("jfzr.skill.mpRegenFullSeconds");
    System.setProperty("jfzr.skill.mpRegenFullSeconds", "30");
    try {
      try (var conn = db.open();
          var ps = conn.prepareStatement(
              "UPDATE character_combat_mp SET mp=50.0, updated_ms=? WHERE character_id=1")) {
        ps.setLong(1, System.currentTimeMillis() - 40_000L);
        ps.executeUpdate();
      }
      Session freshRested = makeSession(channel, 1, -1.0);
      SkillCast castRested = new SkillCast();
      require(
          castRested.start(db, root, freshRested, quickBody, t0 + 2_000_000_000L),
          "Scenario C: rested cast must succeed");
      require(
          Math.abs(freshRested.combatPlayerMp() - 490.0) < 1e-6,
          "Scenario C: rested character must recover to MaxMp (500) then debit 10 -> 490, got "
              + freshRested.combatPlayerMp());
    } finally {
      if (previousProp == null) {
        System.clearProperty("jfzr.skill.mpRegenFullSeconds");
      } else {
        System.setProperty("jfzr.skill.mpRegenFullSeconds", previousProp);
      }
    }
  }

  private static void checkScenarioD(Database db, Path root, EmbeddedChannel channel)
      throws Exception {
    byte[] heavyBody = castBody(HEAVY_SKILL);
    long t0 = 40_000_000_000L;

    // Cross-character isolation: character 1 has active cooldown & low MP; character 2 is unaffected.
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("DELETE FROM character_skill_cooldown");
      st.execute("DELETE FROM character_combat_mp");
    }
    Session char1 = makeSession(channel, 1, 500.0);
    SkillCast cast1 = new SkillCast();
    require(cast1.start(db, root, char1, heavyBody, t0), "Scenario D: char1 cast must succeed");

    Session char2 = makeSession(channel, 2, -1.0);
    SkillCast cast2 = new SkillCast();
    require(
        cast2.start(db, root, char2, heavyBody, t0 + 50_000_000L),
        "Scenario D: char2 must not be blocked by char1 cooldown");
    require(
        Math.abs(char2.combatPlayerMp() - 470.0) < 1e-6,
        "Scenario D: char2 must initialize to its own MaxMp (500-30=470), got "
            + char2.combatPlayerMp());

    // Practice room isolation: bindPractice in authorized practice stage must not write to DB tables.
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("DELETE FROM character_skill_cooldown WHERE character_id=2");
      st.execute("DELETE FROM character_combat_mp WHERE character_id=2");
    }
    Session practiceSession = makeSession(channel, 2, -1.0);
    practiceSession.currentStage(PRACTICE_STAGE);
    practiceSession.dungeonRunId("run-practice-1");
    practiceSession.dungeonDifficulty(1);

    SkillCast practiceCast = new SkillCast();
    practiceCast.bindPractice(db, root, practiceSession);
    require(
        practiceCast.start(db, root, practiceSession, heavyBody, t0 + 1_000_000_000L),
        "Scenario D: practice room cast must succeed");
    require(
        !practiceCast.start(db, root, practiceSession, heavyBody, t0 + 1_200_000_000L),
        "Scenario D: practice room still enforces in-memory cooldown before reset");
    require(
        countRows(db, "character_skill_cooldown", 2) == 0,
        "Scenario D: practice room cast must not write character_skill_cooldown");
    require(
        countRows(db, "character_combat_mp", 2) == 0,
        "Scenario D: practice room cast must not write character_combat_mp");
    require(
        practiceCast.resetPracticeCooldowns(db, practiceSession),
        "Scenario D: resetPracticeCooldowns must succeed in authorized practice room");
    require(
        practiceCast.start(db, root, practiceSession, heavyBody, t0 + 1_400_000_000L),
        "Scenario D: practice room cast must succeed immediately after resetPracticeCooldowns");
    require(
        countRows(db, "character_skill_cooldown", 2) == 0
            && countRows(db, "character_combat_mp", 2) == 0,
        "Scenario D: practice reset and recast must leave persistent tables untouched");
  }

  private static void deleteTree(Path root) throws IOException {
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path scratch = Files.createTempDirectory("skill-cooldown-persistence-");
    EmbeddedChannel channel = new EmbeddedChannel();
    SoloBalance solo = SoloBalance.from(new java.util.Properties());
    try (Database db = seedDatabase(scratch, solo)) {
      Path root = writeFixtureRoot(scratch);
      checkScenarioAAndB(db, root, channel);
      checkScenarioC(db, root, channel);
      checkScenarioD(db, root, channel);
      System.out.println(
          "PASS SkillCooldownPersistenceRegression: scenarios A, B, C, and D verified");
    } finally {
      channel.finishAndReleaseAll();
      deleteTree(scratch);
    }
  }
}
