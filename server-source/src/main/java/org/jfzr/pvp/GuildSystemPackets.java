// 【职责】把原公会操作码分流到各业务模块，收发仍走原 Session。
// 【上下游】GuildExpeditionService 保留原入口，本模块只管具体业务。
// 【不变量】完成原请求字段和公会判断后才允许业务模块更新。
// 【修改指南】先核对正常 SQLite 落盘与原 P12 报文，再改行为。
package org.jfzr.pvp;

import static org.jfzr.pvp.GuildExpeditionService.OP_CHANGE_GUILD_ID;
import static org.jfzr.pvp.GuildExpeditionService.OP_CLEAR_INFO;
import static org.jfzr.pvp.GuildExpeditionService.OP_EXPIRE_GUILD_SKILL;
import static org.jfzr.pvp.GuildExpeditionService.OP_EXTEND_GUILD_SKILL_EXPIRATION;
import static org.jfzr.pvp.GuildExpeditionService.OP_GET_GUILD_BOSS_INFOS;
import static org.jfzr.pvp.GuildExpeditionService.OP_GET_GUILD_BOSS_REWARD_INFO;
import static org.jfzr.pvp.GuildExpeditionService.OP_GUILD_BAN_SIEGE_SKILLS;
import static org.jfzr.pvp.GuildExpeditionService.OP_GUILD_BID_SIEGE;
import static org.jfzr.pvp.GuildExpeditionService.OP_GUILD_COMP_APPLY;
import static org.jfzr.pvp.GuildExpeditionService.OP_GUILD_COMP_BAN_SKILL;
import static org.jfzr.pvp.GuildExpeditionService.OP_GUILD_COMP_MATCH_INFO;
import static org.jfzr.pvp.GuildExpeditionService.OP_GUILD_COMP_RECORD;
import static org.jfzr.pvp.GuildExpeditionService.OP_GUILD_COMP_STAGE_INFO;
import static org.jfzr.pvp.GuildExpeditionService.OP_GUILD_COMP_START_STAGE;
import static org.jfzr.pvp.GuildExpeditionService.OP_GUILD_CONTRIB_RANK;
import static org.jfzr.pvp.GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA;
import static org.jfzr.pvp.GuildExpeditionService.OP_GUILD_DONATE_SIEGE_POINT;
import static org.jfzr.pvp.GuildExpeditionService.OP_GUILD_GET_SIEGE_ENTRY;
import static org.jfzr.pvp.GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD;
import static org.jfzr.pvp.GuildExpeditionService.OP_GUILD_STAGE_CLEAR_RANK;
import static org.jfzr.pvp.GuildExpeditionService.OP_GUILD_STAGE_CLEAR_TOPS;
import static org.jfzr.pvp.GuildExpeditionService.OP_GUILD_UPDATE_AUTH;
import static org.jfzr.pvp.GuildExpeditionService.OP_GUILD_WITHDRAW_SIEGE;
import static org.jfzr.pvp.GuildExpeditionService.OP_IS_BOSS_STAGE_STARTABLE;
import static org.jfzr.pvp.GuildExpeditionService.OP_LEARN_GUILD_SKILL;
import static org.jfzr.pvp.GuildExpeditionService.OP_MY_RANK_INFO;
import static org.jfzr.pvp.GuildExpeditionService.OP_MY_RANK_LIST;
import static org.jfzr.pvp.GuildExpeditionService.OP_MY_STAGE_RECORDS;
import static org.jfzr.pvp.GuildExpeditionService.OP_RESET_GUILD_SKILL;
import static org.jfzr.pvp.GuildExpeditionService.OP_REWARD_GUILD_BOSS;
import static org.jfzr.pvp.GuildExpeditionService.OP_STAGE_TOP_RECORDS;
import static org.jfzr.pvp.GuildExpeditionService.OP_START_BOSS_STAGE;
import static org.jfzr.pvp.GuildExpeditionService.OP_SUMMON_GUILD_BOSS;
import static org.jfzr.pvp.GuildExpeditionService.OP_TOP_RANK_LIST;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.game.GuildSync;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

final class GuildSystemPackets {
  private GuildSystemPackets() {}

  private static final Set<Integer> COMPETITION_OPCODES = Set.of(
      OP_GUILD_COMP_RECORD, OP_GUILD_COMP_STAGE_INFO, OP_GUILD_COMP_BAN_SKILL,
      OP_GUILD_COMP_APPLY, OP_GUILD_COMP_MATCH_INFO, OP_GUILD_COMP_START_STAGE,
      OP_GUILD_STAGE_CLEAR_TOPS, OP_GUILD_STAGE_CLEAR_RANK, OP_GUILD_CONTRIB_RANK);

  private static final Set<Integer> SKILL_LIFECYCLE_OPCODES = Set.of(
      OP_LEARN_GUILD_SKILL, OP_EXTEND_GUILD_SKILL_EXPIRATION,
      OP_EXPIRE_GUILD_SKILL, OP_RESET_GUILD_SKILL, OP_CHANGE_GUILD_ID);

  private static final Set<Integer> GUILD_BOSS_OPCODES = Set.of(
      OP_SUMMON_GUILD_BOSS, OP_START_BOSS_STAGE, OP_REWARD_GUILD_BOSS,
      OP_GET_GUILD_BOSS_INFOS, OP_IS_BOSS_STAGE_STARTABLE, OP_GET_GUILD_BOSS_REWARD_INFO);

  private static final int NATIVE_TRAILER_BYTES = 3;
  private static final int MAX_NATIVE_PAYLOAD_BYTES = 65526;

  static void handlePacket(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    if (dao == null || packet == null || overrides == null) {
      return;
    }
    int op = packet.opcode();
    String account = session != null && session.account() != null ? session.account() : "";
    overrides.put("Result", 0);
    overrides.put("PlayerId", account);
    if (op == OP_MY_STAGE_RECORDS) {
      GuildExpeditionRecords.fillStages(dao, characterId, overrides);
      return;
    }
    if (op == OP_MY_RANK_LIST || op == OP_MY_RANK_INFO || op == OP_STAGE_TOP_RECORDS) {
      GuildExpeditionRankRead.fill(dao, characterId, packet, overrides);
      return;
    }
    if (op == OP_CLEAR_INFO || op == OP_TOP_RANK_LIST) {
      GuildExpeditionRecords.fillSummary(dao, characterId, overrides);
      return;
    }
    if (COMPETITION_OPCODES.contains(op)) {
      GuildCompetitionService.handlePacket(dao, characterId, session, packet, overrides);
      return;
    }
    if (GUILD_BOSS_OPCODES.contains(op)) {
      GuildBossStages.handleGuildBossPacket(dao, characterId, session, packet, overrides);
      return;
    }
    byte[] rawBody = packet.body();
    byte[] body = normalizeNativePayload(packet);
    if (op == OP_GUILD_WITHDRAW_SIEGE) {
      GuildSiegeBids.handleWithdrawSiegeZone(dao, characterId, body, overrides);
      return;
    }
    if (op == OP_GUILD_BID_SIEGE) {
      GuildSiegeBids.handleBidSiege(dao, characterId, body, overrides);
      return;
    }
    if (op == OP_GUILD_GET_SIEGE_ENTRY) {
      GuildSiegeBoard.fill(dao, characterId, body, overrides);
      return;
    }
    if (op == OP_GUILD_DONATE_SIEGE_POINT) {
      GuildSiegeParticipation.handleDonateSiegePoint(dao, characterId, body, overrides);
      return;
    }
    if (op == OP_GUILD_BAN_SIEGE_SKILLS) {
      GuildSiegeParticipation.handleBanSiegeSkills(dao, characterId, body, overrides);
      return;
    }
    if (op == OP_GUILD_RECEIVE_SIEGE_REWARD) {
      GuildSiegeParticipation.handleReceiveSiegeReward(dao, characterId, body, overrides);
      return;
    }
    if (op == OP_GUILD_DISTRIBUTE_DIA) {
      GuildDiamondDistribution.handleDistributeDia(dao, characterId, body, overrides);
      return;
    }
    if (op == OP_GUILD_UPDATE_AUTH) {
      GuildManagementAuthority.handleUpdateManagementAuthority(dao, characterId, rawBody, body, overrides);
      return;
    }
    if (SKILL_LIFECYCLE_OPCODES.contains(op)) {
      handleAdvancedGuildPacket(dao, characterId, account, op, body, overrides);
    }
  }

  private static byte[] normalizeNativePayload(Packet packet) {
    byte[] body = packet.body();
    if (body == null
        || body.length < NATIVE_TRAILER_BYTES
        || body.length > MAX_NATIVE_PAYLOAD_BYTES + NATIVE_TRAILER_BYTES) {
      return body;
    }
    try {
      return NativeRequestEnvelope.payload(packet, 0, MAX_NATIVE_PAYLOAD_BYTES);
    } catch (IllegalArgumentException trailerlessOrMalformed) {
      return body;
    }
  }

  private static void handleAdvancedGuildPacket(
      P12WaveStateDao dao, int characterId, String account, int op, byte[] body,
      Map<String, Object> overrides) {
    if (characterId <= 0 || !hasGuildBaseTables(dao)) {
      fillAdvancedFailure(op, account, overrides);
      return;
    }
    long nowMs = System.currentTimeMillis();
    List<String> args = decodeWideArgs(body);
    if (body != null && body.length > 0 && args == null) {
      fillAdvancedFailure(op, account, overrides);
      return;
    }
    List<String> safeArgs = args == null ? List.of() : args;
    dao.runAtomic(true, conn -> {
      GuildDao.ensureLifecycleSchema(conn);
      return null;
    });
    if (op == OP_CHANGE_GUILD_ID) {
      String reqGuild = safeArgs.size() >= 2 ? safeArgs.get(0) : "";
      String newName = targetArg(safeArgs);
      long[] syncedGuildId = {0L};
      var res = dao.runAtomic(true, conn -> {
        var renameRes = GuildDao.renameGuild(conn, characterId, reqGuild, newName, nowMs);
        if (renameRes.result() == 0) {
          var actor = GuildDao.loadActorGuild(conn, characterId);
          if (actor != null) {
            syncedGuildId[0] = actor.oid();
          }
        }
        return renameRes;
      });
      overrides.put("GuildId", res.guildId());
      overrides.put("BlockExpiration", SoloGuildProgress.toAppleMicros(res.blockExpirationMs()));
      overrides.put("Result", res.result());
      if (res.result() == 0 && syncedGuildId[0] > 0L) {
        GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
      }
      return;
    }
    long[] syncedGuildId = {0L};
    var res = dao.runAtomic(true, conn -> {
      var lifecycleRes = dispatchSkillLifecycle(conn, characterId, op, safeArgs, nowMs);
      if (lifecycleRes.result() == 0) {
        var actor = GuildDao.loadActorGuild(conn, characterId);
        if (actor != null) {
          syncedGuildId[0] = actor.oid();
        }
      }
      return lifecycleRes;
    });
    overrides.put("Result", res.result());
    if (op == OP_EXTEND_GUILD_SKILL_EXPIRATION) {
      overrides.put("GuildId", res.guildId());
      overrides.put("PlayerId", res.playerId().isBlank() ? account : res.playerId());
      overrides.put("ExpirationTime", SoloGuildProgress.toAppleMicros(res.expirationTimeMs()));
    }
    if (res.result() == 0 && syncedGuildId[0] > 0L) {
      GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
    }
  }

  private static String targetArg(List<String> args) {
    if (args.size() >= 2) {
      return args.get(1);
    }
    if (args.size() == 1) {
      return args.get(0);
    }
    return "";
  }

  private static GuildDao.SkillLifecycleResult dispatchSkillLifecycle(
      Connection conn, int characterId, int op, List<String> args, long nowMs) throws SQLException {
    String reqGuild = args.size() >= 2 ? args.get(0) : "";
    String skillArg = targetArg(args);
    if (op == OP_LEARN_GUILD_SKILL) {
      return SoloGuildProgress.learnSkill(conn, characterId, reqGuild, skillArg, nowMs);
    }
    if (op == OP_EXTEND_GUILD_SKILL_EXPIRATION) {
      return SoloGuildProgress.extendSkillExpiration(conn, characterId, reqGuild, skillArg, nowMs);
    }
    if (op == OP_EXPIRE_GUILD_SKILL) {
      return SoloGuildProgress.expireGuildSkills(conn, characterId, reqGuild, skillArg, nowMs);
    }
    String resetGuild = args.isEmpty() ? "" : args.get(0);
    return SoloGuildProgress.resetGuildSkills(conn, characterId, resetGuild, nowMs);
  }

  private static boolean hasGuildBaseTables(P12WaveStateDao dao) {
    try (Connection conn = dao.database().open()) {
      return GuildDao.hasTable(conn, "game_guild") && GuildDao.hasTable(conn, "guild_member");
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to inspect guild tables", failure);
    }
  }

  private static void fillAdvancedFailure(int op, String account, Map<String, Object> overrides) {
    overrides.put("Result", 1);
    if (op == OP_EXTEND_GUILD_SKILL_EXPIRATION) {
      overrides.put("GuildId", "");
      overrides.put("PlayerId", account);
      overrides.put("ExpirationTime", 0L);
    } else if (op == OP_CHANGE_GUILD_ID) {
      overrides.put("GuildId", "");
      overrides.put("BlockExpiration", 0L);
    }
  }

  private static List<String> decodeWideArgs(byte[] body) {
    if (body == null || body.length == 0) {
      return List.of();
    }
    List<String> out = new ArrayList<>(2);
    int pos = 0;
    while (pos < body.length && out.size() < 2) {
      if (pos + 4 > body.length) {
        return null;
      }
      int units = (body[pos] & 0xFF) | ((body[pos + 1] & 0xFF) << 8);
      int end = pos + 2 + units * 2;
      if (units < 1 || end > body.length || body[end - 2] != 0 || body[end - 1] != 0) {
        return null;
      }
      out.add(new String(body, pos + 2, (units - 1) * 2, StandardCharsets.UTF_16LE));
      pos = end;
    }
    if (pos != body.length) {
      return null;
    }
    return out;
  }
}
