// 【模块职责】解码客户端战斗报告并记录观察字段。
// 【上游入口与下游输出】四类战斗上报走结构化解码；实际命中回执由 StageCombatState 的独立入口负责。
// 【线程模型与不变量】报告不生成战果、回复或扣血，也不构成命中授权。
// 【安全修改指南（供人类与轻量 AI 阅读）】补字段只用已证原结构，保留截断及独立命中路径。

package org.jfzr.feature;

import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * P12 Wave 1: structured decode of the client combat report uplinks.
 *
 * Symbol table: HP = hit points, MP = mana points, serial = actor instance id,
 * u32/u8/i64/bool = wire field types from protocol_wire_v2_closed.json.
 *
 * Record semantics only. No reply frames are emitted, matching the
 * client-authoritative combat model: the projectile-hit answering lane already
 * exists for 0xA6B8 in StageCombatState, while these four uplinks report
 * already-applied combat results. Decoded fields are written to the audit log
 * so offline captures and the coverage ledger can be correlated later.
 *
 * Rollback: -Djfzr.p12.combatReport=false restores the previous
 * unrouted-input behaviour for these four opcodes.
 */
public final class P12CombatReports {
  private static final Logger log = LoggerFactory.getLogger(P12CombatReports.class);
  public static final boolean ENABLED =
      Boolean.parseBoolean(System.getProperty("jfzr.p12.combatReport", "true"));
  public static final int OP_DAMAGE = 18750;
  public static final int OP_HEAL = 36796;
  public static final int OP_CHANGE_HP_RESULTS = 12148;
  public static final int OP_CHANGE_MP_RESULTS = 1201;
  private static final int DAMAGE_PREFIX_BYTES = 18;
  private static final int HEAL_PREFIX_BYTES = 13;

  private P12CombatReports() {}

  /** Wire: TargetSerial, AttackerSerial, ChangeHpInfoHash, CallType, CallSerial, ShowUi. */
  public record DamageReport(
      int targetSerial,
      int attackerSerial,
      int changeHpInfoHash,
      int callType,
      int callSerial,
      boolean showUi,
      int tailBytes) {}

  /** Wire: Serial, DeltaHp, ShowUi. */
  public record HealReport(long serial, long deltaHp, boolean showUi, int tailBytes) {}

  public static boolean supports(int opcode) {
    return opcode == OP_DAMAGE
        || opcode == OP_HEAL
        || opcode == OP_CHANGE_HP_RESULTS
        || opcode == OP_CHANGE_MP_RESULTS;
  }

  public static DamageReport decodeDamage(byte[] body) {
    if (body == null || body.length < DAMAGE_PREFIX_BYTES) {
      return null;
    }
    PacketReader reader = new PacketReader(body);
    int targetSerial = (int) reader.u32();
    int attackerSerial = (int) reader.u32();
    int changeHpInfoHash = (int) reader.u32();
    int callType = reader.u8();
    int callSerial = (int) reader.u32();
    boolean showUi = reader.u8() != 0;
    return new DamageReport(
        targetSerial,
        attackerSerial,
        changeHpInfoHash,
        callType,
        callSerial,
        showUi,
        reader.remaining());
  }

  public static HealReport decodeHeal(byte[] body) {
    if (body == null || body.length < HEAL_PREFIX_BYTES) {
      return null;
    }
    PacketReader reader = new PacketReader(body);
    long serial = reader.u32();
    long deltaHp = reader.u64();
    boolean showUi = reader.u8() != 0;
    return new HealReport(serial, deltaHp, showUi, reader.remaining());
  }

  /** Entry point wired from the GameHandler opcode switch; never throws. */
  public static void handle(GameContext context, Session session, Packet packet) {
    if (!ENABLED) {
      log.info(
          "[p12] combat report op=0x{} suppressed by jfzr.p12.combatReport=false",
          Integer.toHexString(packet.opcode()).toUpperCase());
      return;
    }
    int opcode = packet.opcode();
    if (opcode == OP_DAMAGE) {
      logDamage(packet);
      return;
    }
    if (opcode == OP_HEAL) {
      logHeal(packet);
      return;
    }
    log.info(
        "[p12] 0x{} batch report len={} recorded, no reply",
        Integer.toHexString(opcode).toUpperCase(),
        packet.bodyLength());
  }

  private static void logDamage(Packet packet) {
    DamageReport report = decodeDamage(packet.body());
    if (report == null) {
      log.info("[p12] 0x493E Damage len={} truncated, recorded", packet.bodyLength());
      return;
    }
    log.info(
        "[p12] 0x493E Damage target={} attacker={} infoHash=0x{}",
        new Object[] {
          report.targetSerial(),
          report.attackerSerial(),
          Integer.toHexString(report.changeHpInfoHash()).toUpperCase()
        });
    log.info(
        "[p12] callType={} callSerial={} showUi={} tailBytes={}",
        new Object[] {
          report.callType(), report.callSerial(), report.showUi(), report.tailBytes()
        });
  }

  private static void logHeal(Packet packet) {
    HealReport report = decodeHeal(packet.body());
    if (report == null) {
      log.info("[p12] 0x8FBC Heal len={} truncated, recorded", packet.bodyLength());
      return;
    }
    log.info(
        "[p12] 0x8FBC Heal serial={} deltaHp={} showUi={} tailBytes={}",
        new Object[] {report.serial(), report.deltaHp(), report.showUi(), report.tailBytes()});
  }
}