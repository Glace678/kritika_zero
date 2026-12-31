/* 【模块职责】验证 ActorEquipmentStatusSync 空参数、空房间链、非有限浮点前置校验与 0x221A 编解码回环。
 * 【上游入口与下游输出】独立运行无资产单元测试，覆盖 ActorEquipmentStatusSync 与 StatusBundleCodec；不依赖数据库或网络。
 * 【线程模型与不变量】纯内存单线程测试；非法空参数、截断/尾字节/负计数/非有限浮点必须抛出 IllegalArgumentException 且不污染会话状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 ActorEquipmentStatusSync 或 StatusBundleCodec 时同步运行本测试。
 */

package org.jfzr.zenith;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ActorEquipmentStatusSync;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StatusBundleCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;

public final class L044ActorEquipmentStatusSyncTest {
  private static final int PLAYER_SERIAL = 0x10203040;

  private L044ActorEquipmentStatusSyncTest() {}

  public static void main(String[] args) throws Exception {
    verifyNullArgumentRejection();
    verifyPublishPreValidation();
    verifyRewriteStageRoomAndNonFinitePanel();
    verifyStatusBundleCodecMalformedPayloads();
    verifyFullRoundTripByteEquality();
    System.out.println("l044_actor_equipment_status_sync: all checks passed");
  }

  private static void verifyNullArgumentRejection() throws Exception {
    Session session = new Session("l044-null-check", null, Stage.GAME);
    Packet packet = new Packet(StatusBundleCodec.OPCODE, new byte[0]);
    GameContext dummyContext = allocateDummyContext();

    expectIllegalArg(
        "afterPacket(null, session, packet)",
        () -> ActorEquipmentStatusSync.afterPacket(null, session, packet));
    expectIllegalArg(
        "afterPacket(ctx, null, packet)",
        () -> ActorEquipmentStatusSync.afterPacket(dummyContext, null, packet));
    expectIllegalArg(
        "afterPacket(ctx, session, null)",
        () -> ActorEquipmentStatusSync.afterPacket(dummyContext, session, null));
    expectIllegalArg(
        "publish(null, session)",
        () -> ActorEquipmentStatusSync.publish(null, session));
    expectIllegalArg(
        "publish(ctx, null)",
        () -> ActorEquipmentStatusSync.publish(dummyContext, null));
    expectIllegalArg(
        "rewriteCapturedStatus(null, packet)",
        () -> ActorEquipmentStatusSync.rewriteCapturedStatus(null, packet));
    expectIllegalArg(
        "rewriteCapturedStatus(session, null)",
        () -> ActorEquipmentStatusSync.rewriteCapturedStatus(session, null));
    expectIllegalArg(
        "rewriteCapturedStatus(null, null)",
        () -> ActorEquipmentStatusSync.rewriteCapturedStatus(null, null));
  }

  private static void verifyPublishPreValidation() throws Exception {
    Method validator =
        ActorEquipmentStatusSync.class.getDeclaredMethod("validateFiniteStatusValues", Map.class);
    validator.setAccessible(true);

    expectReflectiveIllegalArg("validateFiniteStatusValues(null)", validator, null, null);

    Map<String, Double> withNullValue = new LinkedHashMap<>();
    withNullValue.put("AttackPower", null);
    expectReflectiveIllegalArg(
        "validateFiniteStatusValues(null value)", validator, withNullValue, "AttackPower");

    Map<String, Double> withNaN = new LinkedHashMap<>();
    withNaN.put("MaxHp", Double.NaN);
    expectReflectiveIllegalArg(
        "validateFiniteStatusValues(NaN)", validator, withNaN, "MaxHp");

    Map<String, Double> withPosInf = new LinkedHashMap<>();
    withPosInf.put("AttackSpeed", Double.POSITIVE_INFINITY);
    expectReflectiveIllegalArg(
        "validateFiniteStatusValues(+Infinity)", validator, withPosInf, "AttackSpeed");

    Map<String, Double> withNegInf = new LinkedHashMap<>();
    withNegInf.put("Defense", Double.NEGATIVE_INFINITY);
    expectReflectiveIllegalArg(
        "validateFiniteStatusValues(-Infinity)", validator, withNegInf, "Defense");
  }

  private static void verifyRewriteStageRoomAndNonFinitePanel() throws Exception {
    byte[] validBody = StatusBundleCodec.build(PLAYER_SERIAL, sampleStats());
    Packet validPacket = new Packet(StatusBundleCodec.OPCODE, validBody);

    Session session = new Session("l044-rewrite", null, Stage.GAME);
    session.playerSerial(PLAYER_SERIAL);

    // 非 0x221A 直接原样返回
    Packet otherPacket = new Packet(0x1000, new byte[] {1, 2, 3});
    assertSame(
        otherPacket,
        ActorEquipmentStatusSync.rewriteCapturedStatus(session, otherPacket),
        "非 0x221A 应直接返回原包");

    // actorStatusValues 为空时直接原样返回
    assertSame(
        validPacket,
        ActorEquipmentStatusSync.rewriteCapturedStatus(session, validPacket),
        "空 actorStatusValues 应直接返回原包");

    session.actorStatusValues(sampleStats());

    // serial 不匹配时直接原样返回
    Packet otherSerial =
        new Packet(StatusBundleCodec.OPCODE, StatusBundleCodec.build(PLAYER_SERIAL + 1, sampleStats()));
    assertSame(
        otherSerial,
        ActorEquipmentStatusSync.rewriteCapturedStatus(session, otherSerial),
        "serial 不匹配应直接返回原包");

    // 非有限面板值必须在合入前抛出带属性键名的 IllegalArgumentException
    verifyNonFinitePanelValue(session, validPacket, "AttackPower", Double.NaN);
    verifyNonFinitePanelValue(session, validPacket, "CriticalRate", Double.POSITIVE_INFINITY);
    verifyNonFinitePanelValue(session, validPacket, "DamagePlusRate", Double.NEGATIVE_INFINITY);
    verifyRewriteNullStageRoomOrCombat(validPacket);
  }

  private static void verifyRewriteNullStageRoomOrCombat(Packet validPacket) throws Exception {
    // stageRoom().combat() == null 时安全返回原合法包
    Session nullCombatSession = new Session("l044-null-combat", null, Stage.GAME);
    nullCombatSession.playerSerial(PLAYER_SERIAL);
    nullCombatSession.actorStatusValues(sampleStats());
    setField(nullCombatSession.stageRoom(), StageRoom.class, "combat", null);
    assertSame(
        validPacket,
        ActorEquipmentStatusSync.rewriteCapturedStatus(nullCombatSession, validPacket),
        "stageRoom().combat() 为空时应返回原合法包");

    // stageRoom() == null 时（如主城未入副本）安全返回原合法包
    Session nullRoomSession = new Session("l044-null-room", null, Stage.GAME);
    nullRoomSession.playerSerial(PLAYER_SERIAL);
    nullRoomSession.actorStatusValues(sampleStats());
    Object actors = getField(nullRoomSession, Session.class, "actors");
    setField(actors, actors.getClass(), "stageRoom", null);
    assertSame(
        validPacket,
        ActorEquipmentStatusSync.rewriteCapturedStatus(nullRoomSession, validPacket),
        "stageRoom() 为空时应返回原合法包");
  }

  private static void verifyNonFinitePanelValue(
      Session session, Packet validPacket, String badKey, double badValue) {
    Map<String, Double> badStats = new LinkedHashMap<>(sampleStats());
    badStats.put(badKey, badValue);
    session.actorStatusValues(badStats);
    IllegalArgumentException ex =
        expectIllegalArg(
            "rewriteCapturedStatus non-finite panel " + badKey + "=" + badValue,
            () -> ActorEquipmentStatusSync.rewriteCapturedStatus(session, validPacket));
    if (ex.getMessage() == null || !ex.getMessage().contains(badKey)) {
      throw new AssertionError("异常消息应包含属性键名 " + badKey + "，实际为: " + ex.getMessage());
    }
  }

  private static void verifyStatusBundleCodecMalformedPayloads() {
    byte[] validBody = StatusBundleCodec.build(PLAYER_SERIAL, sampleStats());
    Session session = new Session("l044-malformed", null, Stage.GAME);
    session.playerSerial(PLAYER_SERIAL);
    session.actorStatusValues(sampleStats());

    // 截断负载
    for (int len : new int[] {0, 3, 4, 8, 11, validBody.length - 1}) {
      byte[] truncated = Arrays.copyOf(validBody, len);
      expectIllegalArg("StatusBundleCodec.parse truncated len=" + len, () -> StatusBundleCodec.parse(truncated));
      expectIllegalArg(
          "rewriteCapturedStatus truncated len=" + len,
          () -> ActorEquipmentStatusSync.rewriteCapturedStatus(
              session, new Packet(StatusBundleCodec.OPCODE, truncated)));
    }
    expectIllegalArg("StatusBundleCodec.parse null", () -> StatusBundleCodec.parse(null));

    // 尾字节负载
    byte[] withTrailing = Arrays.copyOf(validBody, validBody.length + 1);
    withTrailing[withTrailing.length - 1] = 0x7F;
    expectIllegalArg("StatusBundleCodec.parse trailing byte", () -> StatusBundleCodec.parse(withTrailing));
    expectIllegalArg(
        "rewriteCapturedStatus trailing byte",
        () -> ActorEquipmentStatusSync.rewriteCapturedStatus(
            session, new Packet(StatusBundleCodec.OPCODE, withTrailing)));

    // 负计数负载 (count = -1 / 0xFFFFFFFF)
    byte[] negativeCount = rawBundleBytes(PLAYER_SERIAL, -1, null, 0L);
    expectIllegalArg("StatusBundleCodec.parse negative count", () -> StatusBundleCodec.parse(negativeCount));
    expectIllegalArg(
        "rewriteCapturedStatus negative count",
        () -> ActorEquipmentStatusSync.rewriteCapturedStatus(
            session, new Packet(StatusBundleCodec.OPCODE, negativeCount)));

    verifyStatusBundleCodecNonFinitePayloads(session);
  }

  private static void verifyStatusBundleCodecNonFinitePayloads(Session session) {
    // NaN / +Infinity / -Infinity 负载
    long[] badBits = {
      Double.doubleToRawLongBits(Double.NaN),
      Double.doubleToRawLongBits(Double.POSITIVE_INFINITY),
      Double.doubleToRawLongBits(Double.NEGATIVE_INFINITY)
    };
    for (long bits : badBits) {
      byte[] badFloatBody =
          rawBundleBytes(PLAYER_SERIAL, 1, StatusBundleCodec.statusKey("AttackPower"), bits);
      expectIllegalArg("StatusBundleCodec.parse non-finite bits=" + bits, () -> StatusBundleCodec.parse(badFloatBody));
      expectIllegalArg(
          "rewriteCapturedStatus non-finite bits=" + bits,
          () -> ActorEquipmentStatusSync.rewriteCapturedStatus(
              session, new Packet(StatusBundleCodec.OPCODE, badFloatBody)));
    }

    // StatusBundleCodec.build 拒绝 NaN / Infinity
    expectIllegalArg(
        "StatusBundleCodec.build NaN",
        () -> StatusBundleCodec.build(PLAYER_SERIAL, Map.of("AttackPower", Double.NaN)));
    expectIllegalArg(
        "StatusBundleCodec.build +Infinity",
        () -> StatusBundleCodec.build(PLAYER_SERIAL, Map.of("AttackPower", Double.POSITIVE_INFINITY)));
    expectIllegalArg(
        "StatusBundleCodec.build -Infinity",
        () -> StatusBundleCodec.build(PLAYER_SERIAL, Map.of("AttackPower", Double.NEGATIVE_INFINITY)));
  }

  private static void verifyFullRoundTripByteEquality() {
    Map<String, Double> initialStats = sampleStats();
    byte[] encoded = StatusBundleCodec.build(PLAYER_SERIAL, initialStats);
    StatusBundleCodec.Bundle parsed = StatusBundleCodec.parse(encoded);
    byte[] reencoded = StatusBundleCodec.encode(parsed);
    if (!Arrays.equals(encoded, reencoded)) {
      throw new AssertionError("StatusBundleCodec build->parse->encode 回环字节不一致");
    }

    // rewriteCapturedStatus 恒等回环逐字节相等
    Session session = new Session("l044-roundtrip", null, Stage.GAME);
    session.playerSerial(PLAYER_SERIAL);
    session.actorStatusValues(initialStats);
    Packet rewrittenSame =
        ActorEquipmentStatusSync.rewriteCapturedStatus(
            session, new Packet(StatusBundleCodec.OPCODE, encoded));
    if (!Arrays.equals(encoded, rewrittenSame.body())) {
      throw new AssertionError("rewriteCapturedStatus 同值全量回环字节不一致");
    }

    // rewriteCapturedStatus 更新面板后的全量回环逐字节相等
    Map<String, Double> updatedStats = new LinkedHashMap<>(initialStats);
    updatedStats.put("AttackPower", 19876.5);
    updatedStats.put("MaxHp", 84210.0);
    session.actorStatusValues(updatedStats);
    Packet rewrittenUpdated =
        ActorEquipmentStatusSync.rewriteCapturedStatus(
            session, new Packet(StatusBundleCodec.OPCODE, encoded));
    byte[] expectedUpdated = StatusBundleCodec.build(PLAYER_SERIAL, updatedStats);
    if (!Arrays.equals(expectedUpdated, rewrittenUpdated.body())) {
      throw new AssertionError("rewriteCapturedStatus 更新面板后回环字节与预期 0x221A 不一致");
    }
  }

  private static Map<String, Double> sampleStats() {
    Map<String, Double> stats = new LinkedHashMap<>();
    stats.put("MaxHp", 52000.0);
    stats.put("MaxMp", 12500.0);
    stats.put("AttackPower", 14320.25);
    stats.put("AttackSpeed", 1.35);
    stats.put("CriticalRate", 0.48);
    stats.put("DamagePlusRate", 0.22);
    stats.put("Defense", 6400.5);
    return stats;
  }

  private static byte[] rawBundleBytes(int serial, int count, Integer entryKey, long rawDoubleBits) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    writeU32(out, serial);
    writeU16(out, StatusBundleCodec.STATUS_BUNDLE_FIELD);
    writeU16(out, 52878);
    writeU32(out, count);
    if (entryKey != null) {
      writeU32(out, entryKey);
      writeU32(out, (int) rawDoubleBits);
      writeU32(out, (int) (rawDoubleBits >>> 32));
    }
    return out.toByteArray();
  }

  private static void writeU16(ByteArrayOutputStream out, int value) {
    out.write(value & 0xFF);
    out.write((value >>> 8) & 0xFF);
  }

  private static void writeU32(ByteArrayOutputStream out, int value) {
    writeU16(out, value);
    writeU16(out, value >>> 16);
  }

  private static GameContext allocateDummyContext() throws Exception {
    Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
    Field field = unsafeClass.getDeclaredField("theUnsafe");
    field.setAccessible(true);
    Object unsafe = field.get(null);
    Method allocate = unsafeClass.getMethod("allocateInstance", Class.class);
    return (GameContext) allocate.invoke(unsafe, GameContext.class);
  }

  private static Object getField(Object target, Class<?> owner, String name) throws Exception {
    Field field = owner.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(target);
  }

  private static void setField(Object target, Class<?> owner, String name, Object value)
      throws Exception {
    Field field = owner.getDeclaredField(name);
    field.setAccessible(true);
    field.set(target, value);
  }

  private static void expectReflectiveIllegalArg(
      String label, Method method, Object arg, String expectedKey) {
    try {
      method.invoke(null, arg);
      throw new AssertionError("预期抛出 IllegalArgumentException: " + label);
    } catch (InvocationTargetException wrapped) {
      Throwable cause = wrapped.getCause();
      if (!(cause instanceof IllegalArgumentException)) {
        throw new AssertionError("预期 IllegalArgumentException(" + label + ")，实际为: " + cause);
      }
      if (expectedKey != null && (cause.getMessage() == null || !cause.getMessage().contains(expectedKey))) {
        throw new AssertionError("异常消息应包含 " + expectedKey + "，实际为: " + cause.getMessage());
      }
    } catch (ReflectiveOperationException ex) {
      throw new AssertionError("反射调用失败: " + label, ex);
    }
  }

  private static IllegalArgumentException expectIllegalArg(String label, Runnable action) {
    try {
      action.run();
      throw new AssertionError("预期抛出 IllegalArgumentException: " + label);
    } catch (IllegalArgumentException expected) {
      return expected;
    } catch (Throwable other) {
      throw new AssertionError("预期 IllegalArgumentException(" + label + ")，实际为: " + other, other);
    }
  }

  private static void assertSame(Object expected, Object actual, String message) {
    if (expected != actual) {
      throw new AssertionError(message);
    }
  }
}
