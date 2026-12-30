// 【模块职责】L073 公会攻城权限与战绩守卫胶囊：阻断客户端篡改攻城战绩及跨公会/越权报名与踢人。
// 【上游入口与下游输出】供 PvpPacketHandler/PvpMatchStore 在 OP_REFRESH_SIEGE、OP_JOIN_SIEGE_ENTRY、OP_KICK_SIEGE_ENTRY 接线调用，返回布尔放行裁决。
// 【线程模型与不变量】纯函数无状态工具类，线程安全；客户端默认不可改写攻城分/阶段，非同公会或无有效公会 ID 一律拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更校验规则后必须运行 L073_PvpSiegeAuthGuardTest 与 PvpArenaBettingFuzzTest。
package org.jfzr.redteam.guards;

import java.util.Locale;

/**
 * Plug-and-play authorization and authoritative-state guard capsule for Guild Siege PvP flows.
 *
 * <p>Blocks client-initiated {@code OP_REFRESH_SIEGE (0x2642)} score/step/status mutations and
 * enforces server-authoritative guild ownership and officer rank checks for siege entry management.
 */
public final class L073_PvpSiegeAuthGuard {
  private static final String GRADE_MASTER = "MASTER";
  private static final String GRADE_MANAGER = "MANAGER";

  private L073_PvpSiegeAuthGuard() {}

  /**
   * Determines whether a siege score/step/status mutation is permitted.
   *
   * <p>Client-originated {@code OP_REFRESH_SIEGE (0x2642)} packets must pass {@code false} and are
   * restricted to read-only state synchronization; only server-authoritative combat/settlement
   * paths may pass {@code true}.
   *
   * @param isServerAuthoritative {@code true} only for trusted server-side combat/settlement logic
   * @return {@code true} if mutating siege score/step/status is allowed
   */
  public static boolean allowClientSiegeScoreMutation(boolean isServerAuthoritative) {
    return isServerAuthoritative;
  }

  /**
   * Validates whether an actor may manage (join/leave/kick) a siege entry based on
   * server-authoritative guild membership and officer rank.
   *
   * @param actorGuildId server-verified guild OID of the acting character ({@code <= 0} if unguilded)
   * @param targetGuildId server-verified or requested target guild OID ({@code <= 0} is rejected)
   * @param hasOfficerPrivilege {@code true} if the actor holds guild officer rank (MASTER/MANAGER)
   * @param actorCharId acting character ID
   * @param targetCharId target character ID
   * @return {@code true} if the operation is authorized
   */
  public static boolean canManageSiegeEntry(
      long actorGuildId,
      long targetGuildId,
      boolean hasOfficerPrivilege,
      long actorCharId,
      long targetCharId) {
    if (actorCharId <= 0L || targetCharId <= 0L) {
      return false;
    }
    if (actorGuildId <= 0L || targetGuildId <= 0L) {
      return false;
    }
    if (actorGuildId != targetGuildId) {
      return false;
    }
    if (actorCharId == targetCharId) {
      return true;
    }
    return hasOfficerPrivilege;
  }

  /**
   * Validates whether an actor may join a guild siege entry for {@code packetGuildId}.
   *
   * @param serverActorGuildId server-verified guild OID from {@code guild_member}
   * @param packetGuildId guild OID supplied in the client packet
   * @param actorCharId acting character ID
   * @return {@code true} only when the actor belongs to a valid guild matching {@code packetGuildId}
   */
  public static boolean canJoinSiegeEntry(
      long serverActorGuildId, long packetGuildId, long actorCharId) {
    return canManageSiegeEntry(serverActorGuildId, packetGuildId, false, actorCharId, actorCharId);
  }

  /**
   * Validates whether an actor may kick another member from a guild siege entry.
   *
   * <p>Rejects watchers ({@code actorIsWatch == true}), self-kick, unguilded actors, cross-guild
   * targets, and non-officer guild members.
   *
   * @param serverActorGuildId server-verified guild OID of the actor
   * @param targetGuildId guild OID of the target siege entry
   * @param hasOfficerPrivilege {@code true} if the actor has guild officer privilege
   * @param actorIsWatch {@code true} if the actor joined as a spectator ({@code is_watch=1})
   * @param actorCharId acting character ID
   * @param targetCharId target character ID
   * @return {@code true} if kicking the target is authorized
   */
  public static boolean canKickSiegeEntry(
      long serverActorGuildId,
      long targetGuildId,
      boolean hasOfficerPrivilege,
      boolean actorIsWatch,
      long actorCharId,
      long targetCharId) {
    if (actorIsWatch || actorCharId == targetCharId) {
      return false;
    }
    return canManageSiegeEntry(
        serverActorGuildId, targetGuildId, hasOfficerPrivilege, actorCharId, targetCharId);
  }

  /**
   * Checks whether a {@code guild_member.grade} value grants siege entry officer privileges.
   *
   * @param guildGrade guild grade string from {@code GuildDao.ActorGuild.grade()}
   * @return {@code true} for {@code MASTER} or {@code MANAGER}
   */
  public static boolean hasOfficerGrade(String guildGrade) {
    if (guildGrade == null) {
      return false;
    }
    String normalized = guildGrade.trim().toUpperCase(Locale.ROOT);
    return GRADE_MASTER.equals(normalized) || GRADE_MANAGER.equals(normalized);
  }
}
