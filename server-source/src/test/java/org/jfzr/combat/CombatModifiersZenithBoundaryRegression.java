// 【模块职责】回归验证 CombatModifiers、ZenithImpact 与 CombatHandler 边界加固与异常隔离。
// 【上游入口与下游输出】直接驱动 CombatModifiers、DamageFormulaEngine(Zenith)、ZenithImpact 与 CombatHandler.onHitReport。
// 【线程模型与不变量】离线确定性执行，验证哨兵永不过期、单键溢出饱和、负增伤夹紧与算术异常隔离。
// 【安全修改指南（供人类与轻量 AI 阅读）】传入 resource-minimal 路径运行；保留全部正反例与既有异常契约校验。

package org.jfzr.combat;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SingleplayerBalanceProfile;
import org.jfzr.combat.DamageFormulaEngine.Actor;
import org.jfzr.combat.DamageFormulaEngine.Attack;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class CombatModifiersZenithBoundaryRegression {
  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }

  private static void checkThrows(Class<? extends Throwable> type, Runnable action, String message) {
    try {
      action.run();
    } catch (Throwable err) {
      if (type.isInstance(err)) {
        return;
      }
      throw new AssertionError("FAILED (" + message + "): expected " + type.getSimpleName() + ", got " + err, err);
    }
    throw new AssertionError("FAILED (" + message + "): expected " + type.getSimpleName() + " but succeeded");
  }

  private static void verifySentinelAtNegativeNow() {
    var mods = new CombatModifiers();
    mods.put("s", Map.of("AttackPower", 500.0), Long.MAX_VALUE);
    var base = Map.of("AttackPower", 1000.0);
    check(mods.apply(base, -1000L).get("AttackPower") == 1500.0,
        "Long.MAX_VALUE sentinel preserved at now=-1000L");
    check(mods.apply(base, Long.MIN_VALUE).get("AttackPower") == 1500.0,
        "Long.MAX_VALUE sentinel preserved at now=Long.MIN_VALUE");
    check(mods.apply(base, 0L).get("AttackPower") == 1500.0,
        "Long.MAX_VALUE sentinel preserved at now=0L");
    check(mods.apply(base, Long.MAX_VALUE).get("AttackPower") == 1500.0,
        "Long.MAX_VALUE sentinel preserved at now=Long.MAX_VALUE");

    // Verify normal wrap-around timed expiry still works alongside sentinel.
    long start = Long.MAX_VALUE - 50L;
    long end = start + 100L;
    mods.put("timed", Map.of("AttackPower", 200.0), end);
    check(mods.apply(base, end - 1L).get("AttackPower") == 1700.0,
        "timed buff active before wrapped deadline");
    check(mods.apply(base, end).get("AttackPower") == 1500.0,
        "timed buff expires at wrapped deadline while sentinel remains");
  }

  private static void verifyFourArgPermanentSentinel() {
    var mods = new CombatModifiers();
    var base = Map.of("AttackPower", 1000.0);
    mods.put("perm_4arg", Map.of("AttackPower", 500.0), Long.MAX_VALUE, -100L);
    check(mods.apply(base, -50L).get("AttackPower") == 1500.0,
        "4-arg put with Long.MAX_VALUE sentinel at now=-100L must remain active at now=-50L");
    check(mods.apply(base, Long.MAX_VALUE).get("AttackPower") == 1500.0,
        "4-arg put with Long.MAX_VALUE sentinel must remain active at Long.MAX_VALUE");
    check(mods.apply(base, Long.MIN_VALUE).get("AttackPower") == 1500.0,
        "4-arg put with Long.MAX_VALUE sentinel must survive Long.MAX_VALUE -> Long.MIN_VALUE wrap");
  }

  private static void verifyEmptyModifiersRateFloorClamp() {
    var mods = new CombatModifiers();
    var validBase = Map.of("AttackPower", 1000.0, "DamagePlusRate", -0.5);
    check(mods.apply(validBase, 0L) == validBase,
        "empty modifiers with in-bound DamagePlusRate must keep zero-copy fast path");

    var outOfBoundsBase = Map.of(
        "AttackPower", 1000.0,
        "DamagePlusRate", -5.0,
        "DamagePlusRateToBossMonster", -2.5);
    var clamped = mods.apply(outOfBoundsBase, 0L);
    check(clamped != outOfBoundsBase,
        "empty modifiers with out-of-bound rate must allocate clamped copy");
    check(clamped.get("DamagePlusRate") == -0.99,
        "empty modifiers must clamp DamagePlusRate=-5.0 to -0.99, got " + clamped.get("DamagePlusRate"));
    check(clamped.get("DamagePlusRateToBossMonster") == -0.99,
        "empty modifiers must clamp DamagePlusRateToBossMonster=-2.5 to -0.99");
    check(clamped.get("AttackPower") == 1000.0,
        "empty modifiers clamp must preserve unrelated attributes");
  }

  private static void verifyPutPermanentInvalidDoesNotAdvanceClock() throws Exception {
    var mods = new CombatModifiers();
    mods.put("timed", Map.of("AttackPower", 200.0), 500L);
    mods.apply(Map.of("AttackPower", 1000.0), 100L);

    Field lastObservedField = CombatModifiers.class.getDeclaredField("lastObservedNow");
    lastObservedField.setAccessible(true);
    long before = lastObservedField.getLong(mods);
    check(before == 100L, "baseline lastObservedNow must be 100L");

    checkThrows(IllegalArgumentException.class,
        () -> mods.putPermanent("bad_nan", Map.of("AttackPower", Double.NaN), 10_000L),
        "putPermanent with NaN delta must throw IllegalArgumentException");
    long after = lastObservedField.getLong(mods);
    check(after == before,
        "invalid putPermanent must not advance lastObservedNow (before=" + before + ", after=" + after + ")");
    check(mods.apply(Map.of("AttackPower", 1000.0), 200L).get("AttackPower") == 1200.0,
        "invalid putPermanent must not prune existing timed effect");
  }

  private static void verifyPerKeyOverflowSaturation() {
    var mods = new CombatModifiers();
    var base = Map.of("AttackPower", 1000.0, "CustomOverflow", 0.0);
    mods.putPermanent("valid_buff", Map.of("AttackPower", 500.0));
    mods.putPermanent("overflow_1", Map.of("CustomOverflow", Double.MAX_VALUE));
    mods.putPermanent("overflow_2", Map.of("CustomOverflow", Double.MAX_VALUE));
    var pos = mods.apply(base, 100L);
    check(pos.get("AttackPower") == 1500.0,
        "valid AttackPower preserved when unrelated key overflows to +Infinity");
    check(Double.isFinite(pos.get("CustomOverflow")) && pos.get("CustomOverflow") > 0.0,
        "positive overflow key saturated to finite positive bound");

    mods.clear();
    mods.putPermanent("valid_buff", Map.of("AttackPower", 250.0));
    mods.putPermanent("neg_1", Map.of("CustomOverflow", -Double.MAX_VALUE));
    mods.putPermanent("neg_2", Map.of("CustomOverflow", -Double.MAX_VALUE));
    var neg = mods.apply(base, 100L);
    check(neg.get("AttackPower") == 1250.0,
        "valid AttackPower preserved when unrelated key overflows to -Infinity");
    check(Double.isFinite(neg.get("CustomOverflow")) && neg.get("CustomOverflow") < 0.0,
        "negative overflow key saturated to finite negative bound");
  }

  private static void verifyDeterministicOrderAndRateBounds() {
    // Non-associative floating point sequence verifies deterministic insertion order.
    var base = Map.of("AttackPower", 0.0);
    double expected = -1.0;
    for (int run = 0; run < 20; run++) {
      var mods = new CombatModifiers();
      mods.putPermanent("a_big", Map.of("AttackPower", 1e16));
      mods.putPermanent("b_one", Map.of("AttackPower", 1.0));
      mods.putPermanent("c_neg", Map.of("AttackPower", -1e16));
      double val = mods.apply(base, 0L).get("AttackPower");
      if (run == 0) {
        expected = val;
      } else {
        check(val == expected, "deterministic stacking order across runs");
      }
    }

    // Sensitive rate lower-bound protection.
    var mods = new CombatModifiers();
    mods.putPermanent("debuff", Map.of(
        "DamagePlusRate", -11.0,
        "DamagePlusRateToBossMonster", -5.0,
        "DamagePlusRateToSuperiorMonster", -3.0,
        "DamagePlusRateToSuperArmor", -2.0,
        "DamagePlusRateForCounter", -1.5));
    var clamped = mods.apply(Map.of("AttackPower", 1000.0), 0L);
    for (String key : new String[] {
        "DamagePlusRate",
        "DamagePlusRateToBossMonster",
        "DamagePlusRateToSuperiorMonster",
        "DamagePlusRateToSuperArmor",
        "DamagePlusRateForCounter"
    }) {
      double value = clamped.get(key);
      check(value > -1.0 && value >= -0.99, key + " clamped above -1.0: " + value);
    }

    // Negative + positive cancellation should not be prematurely clamped.
    mods.clear();
    mods.putPermanent("minus", Map.of("DamagePlusRate", -2.0));
    mods.putPermanent("plus", Map.of("DamagePlusRate", 3.0));
    check(mods.apply(Map.of("AttackPower", 1000.0), 0L).get("DamagePlusRate") == 1.0,
        "negative and positive DamagePlusRate cancel accurately before lower-bound clamp");
  }

  private static void verifyZenithImpactClamping(FormulaTables tables) {
    var zenithEngine = new DamageFormulaEngine(tables, SingleplayerBalanceProfile.DEFAULT_PHASE4, true);
    check(zenithEngine.usesZenith(), "Zenith mode enabled");
    var target = new Actor(1, false, "NORMAL", Map.of());

    // Extreme negative DamagePlusRate (-11.0) must not throw ArithmeticException.
    var negRatePlayer = new Actor(1, true, "PLAYER", Map.of("AttackPower", 1000.0, "DamagePlusRate", -11.0));
    var hit = zenithEngine.roll(negRatePlayer, target, Attack.ORDINARY, 1.0, 1.0);
    check(hit.amount() >= 1L, "Zenith roll with DamagePlusRate=-11.0 returns positive damage: " + hit.amount());

    // Exact -1.0 boundary must also succeed.
    var exactNegOne = new Actor(1, true, "PLAYER", Map.of("AttackPower", 1000.0, "DamagePlusRate", -1.0));
    var hitBoundary = zenithEngine.roll(exactNegOne, target, Attack.ORDINARY, 1.0, 1.0);
    check(hitBoundary.amount() >= 1L, "Zenith roll with DamagePlusRate=-1.0 returns positive damage");

    // Negative DamagePlus / TierAttackPower pushing effective <= 0 must floor to positive power.
    var negFlat = new Actor(1, true, "PLAYER", Map.of(
        "AttackPower", 1000.0, "DamagePlus", -5000.0, "TierAttackPower", -2000.0));
    var hitFlat = zenithEngine.roll(negFlat, target, Attack.ORDINARY, 1.0, 1.0);
    check(hitFlat.amount() >= 1L, "Zenith roll with negative DamagePlus/TierAttackPower floors safely");

    // Preserved contracts: AttackPower <= 0 still throws ArithmeticException in ZenithImpact and IAE in roll.
    var zeroPower = new Actor(1, true, "PLAYER", Map.of("AttackPower", 0.0));
    checkThrows(ArithmeticException.class,
        () -> ZenithImpact.evaluate(tables, zeroPower, target, Attack.ORDINARY, 1.0),
        "AttackPower=0 in ZenithImpact.evaluate still throws ArithmeticException");
    checkThrows(IllegalArgumentException.class,
        () -> zenithEngine.roll(zeroPower, target, Attack.ORDINARY, 1.0, 1.0),
        "AttackPower=0 in DamageFormulaEngine.roll still throws IllegalArgumentException");

    // Preserved contracts: damage >= 0x1p53 still throws ArithmeticException.
    var hugePower = new Actor(1, true, "PLAYER", Map.of("AttackPower", 0x1p53));
    checkThrows(ArithmeticException.class,
        () -> zenithEngine.roll(hugePower, target, Attack.ORDINARY, 1.0, 1.0),
        "Zenith damage >= 0x1p53 still throws ArithmeticException");

    // Preserved contracts: invalid draw / non-PvE throws IllegalArgumentException.
    var okPlayer = new Actor(1, true, "PLAYER", Map.of("AttackPower", 1000.0));
    checkThrows(IllegalArgumentException.class,
        () -> ZenithImpact.evaluate(tables, okPlayer, okPlayer, Attack.ORDINARY, 0.5),
        "PvP in ZenithImpact still throws IllegalArgumentException");
    checkThrows(IllegalArgumentException.class,
        () -> ZenithImpact.evaluate(tables, okPlayer, target, Attack.ORDINARY, Double.NaN),
        "NaN draw in ZenithImpact still throws IllegalArgumentException");
  }

  private static byte[] buildSingleHitPayload(int targetSerial, int attackerSerial) {
    byte[] payload = new byte[8 + 109 + 3];
    ByteBuffer buf = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(0, CombatHandler.HIT_MAGIC);
    buf.putInt(4, 1);
    buf.putInt(8 + 8, targetSerial);
    buf.putInt(8 + 12, attackerSerial);
    return payload;
  }

  private static void verifyCombatHandlerArithmeticIsolation(FormulaTables tables) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("test-isolation", channel, Stage.GAME);
      session.characterId(777);
      session.playerSerial(1001);
      session.combatPlayerHp(1000.0);
      // AttackPower = 0x1p65 exceeds 0x1p63 even after armor reduction, triggering ArithmeticException in roll().
      session.actorStatusValues(Map.of("AttackPower", 0x1p65));

      StageCombatState combat = session.stageRoom().combat();
      Field engineField = StageCombatState.class.getDeclaredField("damageEngine");
      engineField.setAccessible(true);
      engineField.set(combat, new DamageFormulaEngine(tables));

      Field levelField = StageCombatState.class.getDeclaredField("roleLevel");
      levelField.setAccessible(true);
      levelField.setInt(combat, 1);

      // Register an alive monster opponent at serial 2001.
      Field rosterField = StageCombatState.class.getDeclaredField("roster");
      rosterField.setAccessible(true);
      Object roster = rosterField.get(combat);

      Class<?> opponentClass = Class.forName("org.jfzr.protocol.StageMonsterRoster$Opponent");
      Constructor<?> oppCtor = opponentClass.getDeclaredConstructor(String.class, NpcCombatStatsResolver.Stats.class);
      oppCtor.setAccessible(true);
      var npcStats = new NpcCombatStatsResolver.Stats(1000L, new Actor(1, false, "NORMAL", Map.of()));
      Object opponent = oppCtor.newInstance("TEST_MOB", npcStats);

      Field opponentsField = roster.getClass().getDeclaredField("opponents");
      opponentsField.setAccessible(true);
      @SuppressWarnings("unchecked")
      Map<Integer, Object> opponents = (Map<Integer, Object>) opponentsField.get(roster);
      opponents.put(2001, opponent);

      Field healthField = StageCombatState.class.getDeclaredField("monsterHealth");
      healthField.setAccessible(true);
      Object monsterHealth = healthField.get(combat);
      var setMax = monsterHealth.getClass().getDeclaredMethod("setMaximum", int.class, double.class);
      setMax.setAccessible(true);
      setMax.invoke(monsterHealth, 2001, 1000.0);
      var setRem = monsterHealth.getClass().getDeclaredMethod("setRemaining", int.class, double.class);
      setRem.setAccessible(true);
      setRem.invoke(monsterHealth, 2001, 1000.0);

      byte[] payload = buildSingleHitPayload(2001, 1001);
      AtomicInteger emitted = new AtomicInteger();
      int applied = CombatHandler.onHitReport(session, payload, (op, body) -> emitted.incrementAndGet());
      check(applied == 0, "CombatHandler.onHitReport isolates ArithmeticException and returns 0");
      check(emitted.get() == 0, "no bogus hit packet emitted on ArithmeticException");
    } finally {
      channel.close();
    }
  }

  private static Path createSyntheticResourceRoot() throws Exception {
    Path dir = Files.createTempDirectory("combat-boundary-res-");
    Path formula = Files.createDirectories(dir.resolve("Common/Script/Formula"));
    Files.writeString(formula.resolve("NpcStatus.lua"),
        "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
    StringBuilder req = new StringBuilder();
    for (String kind : new String[] {"Armor", "CriticalRating", "EvadeCriticalRating", "HitRating", "EvadeRating"}) {
      req.append("Required").append(kind).append("List[1] = 1000;\n")
          .append(kind).append("_BaseProbability = 0.05;\n")
          .append(kind).append("_DeltaPerValueDiff = 0.05;\n")
          .append(kind).append("_Min = 0.0;\n")
          .append(kind).append("_Max = 0.95;\n");
    }
    Files.writeString(formula.resolve("RequiredValueTable.lua"), req.toString());
    Path stage = Files.createDirectories(dir.resolve("Common/Database/Stage"));
    Files.writeString(stage.resolve("StageDifficultySettings.xml"),
        "<Root><StageDifficultySettings><item><Id value='NORMAL'/>"
            + "<StatusIncreaseRate><item><key value='MaxHp'/><value value='1.0'/></item>"
            + "</StatusIncreaseRate></item></StageDifficultySettings></Root>");
    return dir;
  }

  public static void main(String[] args) throws Exception {
    Path synthetic = args.length > 0 ? null : createSyntheticResourceRoot();
    try {
      Path resourceRoot = synthetic != null ? synthetic : Path.of(args[0]);
      FormulaTables tables = FormulaTables.load(resourceRoot);
      verifySentinelAtNegativeNow();
      verifyFourArgPermanentSentinel();
      verifyEmptyModifiersRateFloorClamp();
      verifyPutPermanentInvalidDoesNotAdvanceClock();
      verifyPerKeyOverflowSaturation();
      verifyDeterministicOrderAndRateBounds();
      verifyZenithImpactClamping(tables);
      verifyCombatHandlerArithmeticIsolation(tables);
      System.out.println("CombatModifiersZenithBoundaryRegression: ALL PASS");
    } finally {
      if (synthetic != null) {
        try (var walk = Files.walk(synthetic)) {
          walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
      }
    }
  }
}
