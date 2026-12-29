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
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.protocol.RoleListBuilder;

public final class ZenithCastBoundaryRegression {
  private static final int HAND_SHOT = 0x5c005829;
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

  public static void main(String[] args) throws Exception {
    require(!Boolean.getBoolean("jfzr.test.legacyUplinks"), "native mode required");
    checkEnvelope();
    checkMap();
    checkZenithDamageBoundaries();
    System.out.println("PASS ZenithCastBoundaryRegression: native envelope, targeted choices, and Zenith damage boundaries");
  }
}
