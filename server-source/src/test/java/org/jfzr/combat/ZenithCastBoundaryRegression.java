// 【模块职责】验证 0xA99E 在完整帧校验后只剥离一次尾部，保持旧直解器夹具兼容。
// 【上游入口与下游输出】首关自建角色 HandShot 与参数化技能合成请求；断言只读业务解码结果。
// 【线程模型与不变量】独立 JVM，关闭旧尾帧开关，不接触玩家数据或网络。
// 【安全修改指南（供人类与轻量 AI 阅读）】同时复跑 Phase8PlayabilityRegression 和首关正常施法 TCP 测试。
package org.jfzr.combat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Map;
import org.jfzr.balance.SingleplayerBalanceProfile;
import org.jfzr.combat.DamageFormulaEngine.Actor;
import org.jfzr.combat.DamageFormulaEngine.Attack;
import org.jfzr.data.Database;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class ZenithCastBoundaryRegression {
  private static final int HAND_SHOT = 0x5c005829;
  private static final String MULTI_SKILL = "BoundaryMultiHit";
  // Independent local Python sender: learned HandShot, empty Param, tab zero, sequence 40.
  private static final String NORMAL = "2958005cefc78ece00000000000000000000286836";

  private ZenithCastBoundaryRegression() {}

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }

  private static void checkEnvelope() {
    byte[] frame = HexFormat.of().parseHex(NORMAL);
    byte[] body = NativeRequestEnvelope.payload(new Packet(0xA99E, frame), 18, 2048);
    require(Arrays.equals(body, Arrays.copyOf(frame, 18)), "unexpected payload");
    require(Integer.valueOf(HAND_SHOT).equals(SkillCast.readPayload(body)), "normal cast not decoded");
    require(SkillCast.readPayload(frame) == null, "payload must exclude the envelope");
    for (int i = 0; i < frame.length; i++) {
      try {
        NativeRequestEnvelope.payload(new Packet(0xA99E, Arrays.copyOf(frame, i)), 18, 2048);
        throw new AssertionError("incomplete frame length " + i);
      } catch (IllegalArgumentException rejected) {
        // The boundary must reject partial frames before invoking cast handling.
      }
    }
  }

  private static byte[] targeted(int tab, float dt) {
    return new PacketWriter()
        .u32(HAND_SHOT)
        .fieldTag("Param")
        .u16(Phase8EconomyCodec.MAP_TAG)
        .u32(1)
        .bytes(RoleListBuilder.wstr("TargetPos"))
        .bytes(RoleListBuilder.wstr("100,200,0"))
        .u16(tab)
        .f32(dt)
        .toByteArray();
  }

  private static void checkMap() {
    Integer expected = HAND_SHOT;
    for (int tab = 0; tab < 4; tab++) {
      byte[] targeted = targeted(tab, 0.016f);
      require(expected.equals(SkillCast.readPayload(targeted)), "tab " + tab);
      byte[] oldFixture = new PacketWriter().bytes(targeted).u8(0).u16(0x55aa).toByteArray();
      require(expected.equals(SkillCast.read(oldFixture)), "direct legacy test retained");
      require(SkillCast.readPayload(oldFixture) == null, "extra bytes inside a decoded envelope");
    }
    require(SkillCast.readPayload(targeted(4, 0)) == null, "out of range tab");
    require(SkillCast.readPayload(targeted(1, Float.NaN)) == null, "non-finite delta");
  }

  private static Path createMinimalResourceRoot() throws IOException {
    Path root = Files.createTempDirectory("zenith-impact-regression-");
    Path formulaDir = root.resolve("Common/Script/Formula");
    Path stageDir = root.resolve("Common/Database/Stage");
    Files.createDirectories(formulaDir);
    Files.createDirectories(stageDir);
    Files.writeString(formulaDir.resolve("NpcStatus.lua"),
        "NpcStatus[\"MaxHp\"][1].Basis = 1000;\n", StandardCharsets.ISO_8859_1);
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"),
        "RequiredArmorList[1] = 100;\n"
            + "RequiredCriticalRatingList[1] = 100;\n"
            + "CriticalRating_BaseProbability = 0.05;\n"
            + "CriticalRating_DeltaPerValueDiff = 0.05;\n"
            + "CriticalRating_Min = 0.0;\n"
            + "CriticalRating_Max = 1.0;\n"
            + "RequiredEvadeCriticalRatingList[1] = 100;\n"
            + "EvadeCriticalRating_BaseProbability = 0.05;\n"
            + "EvadeCriticalRating_DeltaPerValueDiff = 0.05;\n"
            + "EvadeCriticalRating_Min = 0.0;\n"
            + "EvadeCriticalRating_Max = 1.0;\n",
        StandardCharsets.ISO_8859_1);
    Files.writeString(stageDir.resolve("StageDifficultySettings.xml"),
        "<Root><StageDifficultySettings>"
            + "<item><Id value=\"NORMAL\"/><StatusIncreaseRate/></item>"
            + "</StageDifficultySettings></Root>\n",
        StandardCharsets.UTF_8);
    return root;
  }

  private static void deleteTree(Path root) throws IOException {
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void rejectNonFinite(
      DamageFormulaEngine engine, Actor source, Actor target, Attack attack) {
    try {
      engine.roll(source, target, attack, 0, 1);
    } catch (IllegalArgumentException | ArithmeticException expected) {
      return;
    }
    throw new AssertionError("non-finite DamageMinusRate must be rejected");
  }

  private static void checkZenithDamageBoundaries() throws IOException {
    Path resourceRoot = createMinimalResourceRoot();
    try {
      FormulaTables tables = FormulaTables.load(resourceRoot);
      var engine = new DamageFormulaEngine(tables, SingleplayerBalanceProfile.DEFAULT_PHASE4, true);
      require(engine.usesZenith(), "zenith engine must be active");
      var attacker = new Actor(1, true, "PLAYER", Map.of("AttackPower", 1000d));
      var baseTarget = new Actor(1, false, "NORMAL", Map.of("Armor", 0d, "DamageMinusRate", 0d));
      var halfTarget = new Actor(1, false, "NORMAL", Map.of("Armor", 0d, "DamageMinusRate", 0.5d));
      var negativeTarget = new Actor(1, false, "NORMAL", Map.of("Armor", 0d, "DamageMinusRate", -0.5d));
      var fullTarget = new Actor(1, false, "NORMAL", Map.of("Armor", 0d, "DamageMinusRate", 1.0d));
      var overTarget = new Actor(1, false, "NORMAL", Map.of("Armor", 0d, "DamageMinusRate", 1.5d));

      long baseDmg = engine.roll(attacker, baseTarget, Attack.ORDINARY, 0, 1).amount();
      long halfDmg = engine.roll(attacker, halfTarget, Attack.ORDINARY, 0, 1).amount();
      long negDmg = engine.roll(attacker, negativeTarget, Attack.ORDINARY, 0, 1).amount();
      long fullDmg = engine.roll(attacker, fullTarget, Attack.ORDINARY, 0, 1).amount();
      long overDmg = engine.roll(attacker, overTarget, Attack.ORDINARY, 0, 1).amount();

      require(baseDmg == 1000L, "baseline DamageMinusRate=0.0 expected 1000, got " + baseDmg);
      require(halfDmg == 500L, "DamageMinusRate=0.5 must halve damage, got " + halfDmg);
      require(negDmg == baseDmg, "negative DamageMinusRate must not amplify damage, got " + negDmg);
      require(fullDmg == 1L, "DamageMinusRate=1.0 must floor at 1L, got " + fullDmg);
      require(overDmg == 1L, "DamageMinusRate>1.0 must not go negative or zero, got " + overDmg);

      var lowAttacker = new Actor(1, true, "PLAYER", Map.of("AttackPower", 50d));
      var guarded = new Attack(1.0, false, true);
      long guardedDmg = engine.roll(lowAttacker, baseTarget, guarded, 0, 1).amount();
      long guardedHalfDmg = engine.roll(lowAttacker, halfTarget, guarded, 0, 1).amount();
      require(guardedDmg >= 1L, "low-attack guarded hit must deal >= 1L, got " + guardedDmg);
      require(guardedHalfDmg >= 1L, "low-attack guarded reduced hit must deal >= 1L, got " + guardedHalfDmg);

      rejectNonFinite(engine, attacker,
          new Actor(1, false, "NORMAL", Map.of("Armor", 0d, "DamageMinusRate", Double.NaN)),
          Attack.ORDINARY);
      rejectNonFinite(engine, attacker,
          new Actor(1, false, "NORMAL", Map.of("Armor", 0d, "DamageMinusRate", Double.POSITIVE_INFINITY)),
          Attack.ORDINARY);
    } finally {
      deleteTree(resourceRoot);
    }
  }

  private static byte[] castBody(String skillId) {
    return new PacketWriter()
        .u32(ItemHash.of(skillId))
        .fieldTag("Param")
        .fieldTag("associative_array")
        .u32(0)
        .u16(0)
        .f32(0.016f)
        .toByteArray();
  }

  private static Session actor() {
    Session session = new Session("cast-boundary", null, Stage.GAME);
    session.characterId(1);
    session.playerSerial(101);
    session.combatPlayerHp(1000);
    session.combatPlayerMp(1000);
    session.actorStatusValues(Map.of("MaxHp", 1000d, "MaxMp", 1000d, "AttackSpeed", 1d));
    return session;
  }

  private static Path skillRoot(Path scratch, String name, String projectileXml) throws Exception {
    Path root = Files.createTempDirectory(scratch, name + "-");
    Path skillDir = Files.createDirectories(root.resolve("Common/Database/Skill"));
    Files.writeString(
        skillDir.resolve("Use.xml"),
        "<allm><Skills><item><Id value='" + MULTI_SKILL + "'/><SkillType value='ACTIVE'/>"
            + "<SkillDetailInfo><AttackNum value='4'/><MaxLevel value='5'/>"
            + "<AttackPowerRate value='200'/><AttackPowerRatePerLevel value='0'/>"
            + "<ConsumeMp value='10'/><Cooldown value='1.0'/></SkillDetailInfo></item>"
            + "</Skills></allm>");
    if (projectileXml != null) {
      Path projDir = Files.createDirectories(root.resolve("Common/Database/Projectile"));
      Files.writeString(projDir.resolve("Table.xml"), projectileXml);
    }
    return root;
  }

  private static void initDb(Database db) throws Exception {
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_skill"
              + " (character_id INTEGER, skill_id TEXT, level INTEGER)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS Projectile"
              + " (AttackPowerRate REAL, SkillIds TEXT, src_file TEXT, _ordinal INTEGER, row_id INTEGER)");
      sql.execute(
          "INSERT INTO character_skill(character_id, skill_id, level) VALUES (1, '"
              + MULTI_SKILL + "', 1)");
    }
  }

  private static void assertRatesAndPulse(Database db, Path root, double... expectedPerHit) {
    Session session = actor();
    SkillCast caster = new SkillCast();
    long now = 1_000_000_000L;
    require(caster.start(db, root, session, castBody(MULTI_SKILL), now), "cast should open");
    SkillCast.Contact first = caster.take(now);
    require(first != null && first.segment() == 0, "first hit immediately eligible");
    require(Math.abs(first.rate() - expectedPerHit[0]) < 1e-9, "unexpected hit 0 rate " + first.rate());
    require(caster.take(now) == null, "same nanosecond must not drain segment 1");
    require(
        caster.take(now + SkillCast.MIN_MULTI_HIT_PULSE_NANOS - 1) == null,
        "sub-pulse interval must not drain segment 1");
    long at = now + SkillCast.MIN_MULTI_HIT_PULSE_NANOS;
    for (int i = 1; i < expectedPerHit.length; i++) {
      SkillCast.Contact hit = caster.take(at);
      require(hit != null && hit.segment() == i, "expected segment " + i);
      require(Math.abs(hit.rate() - expectedPerHit[i]) < 1e-9, "unexpected rate " + hit.rate());
      require(caster.take(at) == null, "same nanosecond after segment " + i);
      at += SkillCast.MIN_MULTI_HIT_PULSE_NANOS;
    }
    require(caster.take(at) == null, "budget must be exhausted after 4 hits");
  }

  private static String projectileRows(String... rates) {
    StringBuilder xml = new StringBuilder("<allm>");
    for (int i = 0; i < rates.length; i++) {
      xml.append("<item type='Test::Projectile'><Id value='p")
          .append(i)
          .append("'/><SkillIds value='")
          .append(MULTI_SKILL)
          .append("'/><AttackPowerRate value='")
          .append(rates[i])
          .append("'/></item>");
    }
    return xml.append("</allm>").toString();
  }

  private static void checkFallbackAndPulse() throws Exception {
    Path scratch = Files.createTempDirectory("cast-boundary-");
    Path dbFile = scratch.resolve("cast.sqlite");
    try (Database db = new Database(dbFile.toString())) {
      initDb(db);
      Path matched = skillRoot(scratch, "matched", projectileRows("75", "125", "50", "150"));
      require(!RegisteredProjectileCatalog.isUntrusted(matched, MULTI_SKILL), "matched clean");
      assertRatesAndPulse(db, matched, 1.5d, 2.5d, 1.0d, 3.0d);
      Path mismatch = skillRoot(scratch, "mismatch", projectileRows("80", "80"));
      assertRatesAndPulse(db, mismatch, 0.5d, 0.5d, 0.5d, 0.5d);
      Path invalidNaN = skillRoot(scratch, "nan", projectileRows("50", "bad", "50", "50"));
      require(RegisteredProjectileCatalog.isUntrusted(invalidNaN, MULTI_SKILL), "NaN untrusted");
      assertRatesAndPulse(db, invalidNaN, 0.5d, 0.5d, 0.5d, 0.5d);
      Path invalidZero = skillRoot(scratch, "zero", projectileRows("50", "0", "50", "50"));
      require(RegisteredProjectileCatalog.isUntrusted(invalidZero, MULTI_SKILL), "zero untrusted");
      assertRatesAndPulse(db, invalidZero, 0.5d, 0.5d, 0.5d, 0.5d);
      Path malformed = skillRoot(scratch, "malformed", "<allm><broken");
      require(RegisteredProjectileCatalog.isUntrusted(malformed, MULTI_SKILL), "malformed untrusted");
      assertRatesAndPulse(db, malformed, 0.5d, 0.5d, 0.5d, 0.5d);
      Path minimal = skillRoot(scratch, "minimal", null);
      require(!RegisteredProjectileCatalog.isUntrusted(minimal, MULTI_SKILL), "clean minimal");
      assertRatesAndPulse(db, minimal, 2.0d, 2.0d, 2.0d, 2.0d);
    } finally {
      try (var walk = Files.walk(scratch)) {
        walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }

  public static void main(String[] args) throws Exception {
    require(!Boolean.getBoolean("jfzr.test.legacyUplinks"), "native mode required");
    checkEnvelope();
    checkMap();
    checkZenithDamageBoundaries();
    checkFallbackAndPulse();
    System.out.println("PASS ZenithCastBoundaryRegression: all cast, damage, pulse, and guard boundaries");
  }
}
