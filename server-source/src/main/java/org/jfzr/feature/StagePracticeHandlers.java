// 【模块职责】实装练习房冷却缩减、属性状态测试、调蓝、免疫防回显与活动选项权威校验。
// 【上游入口与下游输出】由 P12CombatStageService 分流调用，经 StagePracticeControl 校验 PracticeResetGate 与房间状态。
// 【线程模型与不变量】拒绝所有伪计数写入与盲信回显；非练习房及非 GM 请求一律静默拒发或抑制回包。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 PracticeResetGateAndGmGuardsRegression、P12AllWavesRegression 与 LoopG12StageRankingEventRegression。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.StagePracticeControl;
import org.jfzr.protocol.StatusBundleCodec;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class StagePracticeHandlers {
  private static final Logger log = LoggerFactory.getLogger(StagePracticeHandlers.class);
  private static final int MAX_VERIFY_OPTIONS = 64;
  private static final int MAX_PRACTICE_STATUS_ENTRIES = 32;
  private static final int STATUSES_FIELD_TAG = 31937;
  private static final int BUFF_IMMUNE_BODY_LEN = 20;
  private static final int CHANGE_MP_BODY_LEN = 13;
  private static final int NATIVE_TRAILER_BYTES = 3;

  private record StatusRule(String name, double min, double max) {}

  private static final Map<Integer, StatusRule> PRACTICE_STATUS_WHITELIST = buildStatusWhitelist();

  private StagePracticeHandlers() {}

  private static Map<Integer, StatusRule> buildStatusWhitelist() {
    List<StatusRule> rules =
        List.of(
            new StatusRule("AttackPower", -1_000_000.0, 1_000_000.0),
            new StatusRule("DamageRate", -10.0, 100.0),
            new StatusRule("CriticalRate", -100.0, 100.0),
            new StatusRule("CriticalDamageRate", -10.0, 100.0),
            new StatusRule("AttackSpeed", -0.5, 5.0),
            new StatusRule("MoveSpeed", -0.5, 5.0),
            new StatusRule("MaxHp", 0.0, 10_000_000.0),
            new StatusRule("MaxMp", 0.0, 1_000_000.0),
            new StatusRule("Defense", -1_000_000.0, 1_000_000.0),
            new StatusRule("ElementalFire", -1_000.0, 10_000.0),
            new StatusRule("ElementalIce", -1_000.0, 10_000.0),
            new StatusRule("ElementalLightning", -1_000.0, 10_000.0),
            new StatusRule("ElementalDark", -1_000.0, 10_000.0),
            new StatusRule("CooldownRate", -0.9, 0.9));
    LinkedHashMap<Integer, StatusRule> table = new LinkedHashMap<>();
    for (StatusRule rule : rules) {
      table.put(StatusBundleCodec.statusKey(rule.name()), rule);
    }
    return Map.copyOf(table);
  }

  static void handleVerifyEventOption(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    List<Integer> optionIds = parseOptionIds(packet.body(), clientSession);
    if (optionIds.isEmpty()) {
      overrides.put("Results", ContainerPayload.arrayOf(List.of(), 0));
      return;
    }
    List<byte[]> results = new ArrayList<>(optionIds.size());
    for (int optionId : optionIds) {
      boolean valid = verifySingleEventOption(stateDao, characterId, clientSession, optionId);
      results.add(new byte[] {(byte) (valid ? 1 : 0)});
    }
    overrides.put("Results", ContainerPayload.arrayOf(results, 0));
  }

  static byte[] stripNativeTrailerIfNeeded(byte[] body, Session clientSession) {
    if (body == null || body.length == 0) {
      return new byte[0];
    }
    if (body.length >= 8 && readU16(body, 2) == P12BinaryWireCodec.ARRAY_TYPE_TAG) {
      int count = P12WireDecoders.readIntAt(body, 4);
      long expectedLen = 8L + (long) count * 4L;
      if (count >= 0 && count <= MAX_VERIFY_OPTIONS && expectedLen <= body.length) {
        return expectedLen == body.length ? body : Arrays.copyOf(body, (int) expectedLen);
      }
    }
    int effectiveLen = body.length - NATIVE_TRAILER_BYTES;
    if (body.length >= 7 && body.length % 4 != 0 && effectiveLen % 4 == 0) {
      return Arrays.copyOf(body, effectiveLen);
    }
    return body;
  }

  private static List<Integer> parseOptionIds(byte[] body, Session clientSession) {
    byte[] effective = stripNativeTrailerIfNeeded(body, clientSession);
    if (effective.length < 4) {
      return List.of();
    }
    int offset = 0;
    int count;
    if (effective.length >= 8 && readU16(effective, 2) == P12BinaryWireCodec.ARRAY_TYPE_TAG) {
      count = P12WireDecoders.readIntAt(effective, 4);
      offset = 8;
    } else if (effective.length >= 8
        && 4L + (long) P12WireDecoders.readIntAt(effective, 0) * 4L == effective.length) {
      count = P12WireDecoders.readIntAt(effective, 0);
      offset = 4;
    } else if (effective.length % 4 == 0) {
      count = effective.length / 4;
    } else {
      return List.of();
    }
    if (count <= 0 || count > MAX_VERIFY_OPTIONS || (long) offset + (long) count * 4L > effective.length) {
      return List.of();
    }
    List<Integer> ids = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      ids.add(P12WireDecoders.readIntAt(effective, offset + i * 4));
    }
    return ids;
  }

  private static boolean verifySingleEventOption(
      P12WaveStateDao stateDao, int characterId, Session clientSession, int optionId) {
    if (optionId <= 0 || characterId <= 0 || clientSession == null || clientSession.playerSerial() <= 0) {
      return false;
    }
    if (stateDao.loadProgressionLevel(characterId, "event_option_" + optionId, 0) > 0) {
      return true;
    }
    return hasEquippedEventOptionInDb(stateDao, characterId, optionId);
  }

  private static boolean hasEquippedEventOptionInDb(
      P12WaveStateDao stateDao, int characterId, int optionId) {
    if (stateDao == null || stateDao.database() == null) {
      return false;
    }
    try (Connection conn = stateDao.database().open()) {
      if (!tableExists(conn, "p12_dice_reforge_state")) {
        return false;
      }
      boolean hasInventory = tableExists(conn, "character_inventory");
      String sql =
          hasInventory
              ? "SELECT 1 FROM p12_dice_reforge_state r "
                  + "JOIN character_inventory inv ON inv.character_id = r.character_id AND inv.id = r.instance_id "
                  + "WHERE r.character_id = ? AND r.event_option_id = ? LIMIT 1"
              : "SELECT 1 FROM p12_dice_reforge_state r "
                  + "WHERE r.character_id = ? AND r.event_option_id = ? LIMIT 1";
      try (PreparedStatement stmt = conn.prepareStatement(sql)) {
        stmt.setInt(1, characterId);
        stmt.setString(2, Integer.toString(optionId));
        try (ResultSet rs = stmt.executeQuery()) {
          return rs.next();
        }
      }
    } catch (SQLException failure) {
      log.debug("[Action] event option lookup failed char={} option={}: {}", characterId, optionId, failure.getMessage());
      return false;
    }
  }

  static void handleReduceCooldowns(
      P12WaveStateDao stateDao, Session clientSession, Packet packet) {
    StageCombatState room = clientSession.stageRoom().combat();
    boolean practiceAllowed =
        StagePracticeControl.isAuthorizedPractice(room, stateDao.database(), clientSession);
    boolean gmAllowed = !practiceAllowed && P12CombatStageService.hasGmPrivilege(stateDao, clientSession);
    if (!practiceAllowed && !gmAllowed) {
      log.warn(
          "[Security] rejected unprivileged cooldown reduce op=0x961b account='{}'",
          P12CombatStageService.safeAccount(clientSession));
      return;
    }
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    long reduceMs = 0L;
    if (body.length >= 4) {
      int requested = P12WireDecoders.readIntAt(body, 0);
      reduceMs = requested > 0 ? Math.min(requested, 3_600_000L) : 0L;
    }
    StagePracticeControl.reduceCooldowns(room, stateDao.database(), clientSession, gmAllowed, reduceMs);
  }

  static void handleGmCooldownFlag(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (!P12CombatStageService.hasGmPrivilege(stateDao, clientSession)) {
      log.warn(
          "[Security] rejected unprivileged combat flag op=0x{} account='{}'",
          Integer.toHexString(opcode),
          P12CombatStageService.safeAccount(clientSession));
      overrides.put("Result", 1);
      return;
    }
    if (packet.bodyLength() < 1) {
      overrides.put("Result", 1);
      return;
    }
    StageCombatState room = clientSession.stageRoom().combat();
    boolean online = clientSession.channel() != null;
    if (online && !StagePracticeControl.isAuthorizedPractice(room, stateDao.database(), clientSession)) {
      log.warn(
          "[Security] rejected GM combat flag outside authorized practice room op=0x{} account='{}'",
          Integer.toHexString(opcode),
          P12CombatStageService.safeAccount(clientSession));
      overrides.put("Result", 1);
      return;
    }
    boolean enabled = (packet.body()[0] & 0xFF) != 0;
    boolean isInfinite = opcode == P12CombatStageService.OP_SET_SKILL_INFINITE;
    String key = isInfinite ? "skill_infinite_mode" : "ignore_cooldown";
    if (isInfinite) {
      stateDao.putPreference(characterId, key, Boolean.toString(enabled));
    }
    stateDao.upsertProgressionState(characterId, key, Boolean.toString(enabled), enabled ? 1 : 0);
    syncGmPracticeCooldownFlags(stateDao, characterId, clientSession);
  }

  static void syncGmPracticeCooldownFlags(
      P12WaveStateDao stateDao, int characterId, Session clientSession) {
    if (stateDao == null || clientSession == null || clientSession.channel() == null) {
      return;
    }
    boolean infiniteSkill =
        Boolean.parseBoolean(stateDao.getPreference(characterId, "skill_infinite_mode", "false"));
    boolean ignoreCooldown =
        Boolean.parseBoolean(stateDao.loadProgressionValue(characterId, "ignore_cooldown", "false"));
    StageCombatState room = clientSession.stageRoom().combat();
    StagePracticeControl.setGmPracticeCooldownFlags(
        room, stateDao.database(), clientSession, true, infiniteSkill, ignoreCooldown);
  }

  static void handleBuffImmune(
      Session clientSession, Packet packet, Map<String, Object> overrides) {
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    if (clientSession.channel() == null && body.length == 0) {
      return;
    }
    if (body.length < BUFF_IMMUNE_BODY_LEN) {
      overrides.put("zenith.suppressUnresolvedReply", true);
      return;
    }
    int target = P12WireDecoders.readIntAt(body, 0);
    int caster = P12WireDecoders.readIntAt(body, 4);
    int hash = P12WireDecoders.readIntAt(body, 8);
    int level = P12WireDecoders.readIntAt(body, 12);
    int dupCount = P12WireDecoders.readIntAt(body, 16);
    StageCombatState room = clientSession.stageRoom().combat();
    if (!StagePracticeControl.hasValidBuffImmune(
        room, clientSession, target, caster, hash, level, dupCount)) {
      if (clientSession.channel() != null) {
        log.warn(
            "[Security] suppressed unverified OP_BUFF_IMMUNE target={} caster={} account='{}'",
            target,
            caster,
            P12CombatStageService.safeAccount(clientSession));
      }
      overrides.put("zenith.suppressUnresolvedReply", true);
      return;
    }
    overrides.put("TargetSerial", target);
    overrides.put("CasterSerial", caster);
    overrides.put("Hash", hash);
    overrides.put("Level", level);
    overrides.put("DuplicationCount", dupCount);
  }

  static void handleApplyPracticeStatus(
      P12WaveStateDao stateDao,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    StageCombatState room = clientSession.stageRoom().combat();
    if (!StagePracticeControl.isAuthorizedPractice(room, stateDao.database(), clientSession)) {
      if (clientSession.channel() != null) {
        log.warn(
            "[Security] rejected non-practice status apply op=0x92d2 account='{}'",
            P12CombatStageService.safeAccount(clientSession));
      }
      overrides.put("zenith.suppressUnresolvedReply", true);
      return;
    }
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    if (body.length == 0 || (clientSession.channel() != null && body.length == NATIVE_TRAILER_BYTES)) {
      overrides.put("Statuses", ContainerPayload.mapOf(List.of()));
      return;
    }
    Map<String, Double> validated = parseValidatedPracticeStatuses(body);
    if (validated == null || validated.isEmpty()
        || !StagePracticeControl.applyPracticeStatus(room, stateDao.database(), clientSession, validated)) {
      overrides.put("zenith.suppressUnresolvedReply", true);
      return;
    }
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(validated.size());
    for (Map.Entry<String, Double> entry : validated.entrySet()) {
      byte[] key = new PacketWriter().u32(StatusBundleCodec.statusKey(entry.getKey())).toByteArray();
      byte[] val = new PacketWriter().f64(entry.getValue()).toByteArray();
      entries.add(Map.entry(key, val));
    }
    overrides.put("Statuses", ContainerPayload.mapOf(entries));
  }

  private static Map<String, Double> parseValidatedPracticeStatuses(byte[] body) {
    if (body.length < 8) {
      return null;
    }
    int fieldTag = readU16(body, 0);
    int typeTag = readU16(body, 2);
    if ((fieldTag != STATUSES_FIELD_TAG && fieldTag != StatusBundleCodec.STATUS_BUNDLE_FIELD)
        || typeTag != P12BinaryWireCodec.MAP_TYPE_TAG) {
      return null;
    }
    int count = P12WireDecoders.readIntAt(body, 4);
    if (count <= 0 || count > MAX_PRACTICE_STATUS_ENTRIES || 8 + count * 12 > body.length) {
      return null;
    }
    LinkedHashMap<String, Double> validated = new LinkedHashMap<>(count);
    for (int i = 0; i < count; i++) {
      int pos = 8 + i * 12;
      int statusHash = P12WireDecoders.readIntAt(body, pos);
      double value = Double.longBitsToDouble(readLongAt(body, pos + 4));
      StatusRule rule = PRACTICE_STATUS_WHITELIST.get(statusHash);
      if (rule == null || !Double.isFinite(value) || value < rule.min() || value > rule.max()) {
        return null;
      }
      validated.put(rule.name(), value);
    }
    return validated;
  }

  static void handleRequestChangeMp(
      P12WaveStateDao stateDao,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    StageCombatState room = clientSession.stageRoom().combat();
    boolean practiceAllowed =
        StagePracticeControl.isAuthorizedPractice(room, stateDao.database(), clientSession);
    boolean gmAllowed = !practiceAllowed && P12CombatStageService.hasGmPrivilege(stateDao, clientSession);
    if (!practiceAllowed && !gmAllowed) {
      if (clientSession.channel() != null) {
        log.warn(
            "[Security] rejected unprivileged MP change op=0xee0b account='{}'",
            P12CombatStageService.safeAccount(clientSession));
      }
      overrides.put("zenith.suppressUnresolvedReply", true);
      return;
    }
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    if (body.length < CHANGE_MP_BODY_LEN) {
      overrides.put("zenith.suppressUnresolvedReply", true);
      return;
    }
    int serial = P12WireDecoders.readIntAt(body, 0);
    int deltaMp = P12WireDecoders.readIntAt(body, 4);
    boolean showUi = (body[12] & 0xFF) != 0;
    if (serial <= 0 || serial != clientSession.playerSerial()) {
      log.warn(
          "[Security] rejected mismatched MP change serial={} expected={} account='{}'",
          serial,
          clientSession.playerSerial(),
          P12CombatStageService.safeAccount(clientSession));
      overrides.put("zenith.suppressUnresolvedReply", true);
      return;
    }
    double updatedMp =
        StagePracticeControl.changeMp(room, stateDao.database(), clientSession, gmAllowed, deltaMp);
    if (!Double.isFinite(updatedMp)) {
      overrides.put("zenith.suppressUnresolvedReply", true);
      return;
    }
    byte[] keyBytes = new PacketWriter().u32(serial).toByteArray();
    byte[] valBytes = new PacketWriter().f64(updatedMp).toByteArray();
    overrides.put("ChangeMpTable", ContainerPayload.mapOf(List.of(Map.entry(keyBytes, valBytes))));
    overrides.put("ShowUi", showUi);
  }

  private static int readU16(byte[] body, int offset) {
    return (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
  }

  private static long readLongAt(byte[] body, int offset) {
    long lo = Integer.toUnsignedLong(P12WireDecoders.readIntAt(body, offset));
    long hi = Integer.toUnsignedLong(P12WireDecoders.readIntAt(body, offset + 4));
    return lo | (hi << 32);
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (PreparedStatement stmt =
        connection.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      stmt.setString(1, tableName);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }
}
