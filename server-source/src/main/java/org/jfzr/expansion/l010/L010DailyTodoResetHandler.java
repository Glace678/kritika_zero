// 【模块职责】封装 0x4719 每日任务重置事务与 0x8671/0x0069 回包逻辑。
// 【上游入口与下游输出】L010ExpansionRouter 调用；只读复用 DailyGrants 06:00 CST 业务日与 DailyMissionService 事务。
// 【线程模型与不变量】规则表按规范路径加锁缓存；事务内校验重置次数上限、清理未领任务并刷新活跃状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更重置语义或回包格式后运行 build.py 与 L010DailyTodoResetTest。

package org.jfzr.expansion.l010;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.DailyMissionRules;
import org.jfzr.feature.DailyMissionService;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Executes the {@code 0x4719} daily-todo reset transaction and sends {@code 0x8671} and {@code
 * 0x0069}.
 */
public final class L010DailyTodoResetHandler {
  private static final Logger LOG = LoggerFactory.getLogger(L010DailyTodoResetHandler.class);
  private static final int MAX_CACHED_CATALOGS = 8;
  private static final int ACHIEVEMENT_TYPE_TAG = 30598;
  private static final Map<Path, DailyMissionRules> CATALOGS = new HashMap<>();

  /** S2C {@code Apple::Protocol::FromServer::DailyTodoSystem::ResetDailyTodoResult}. */
  public static final int OP_RESET_DAILY_TODO_RESULT = 0x8671;

  /** S2C {@code Apple::Protocol::FromServer::DailyTodoSystem::UpdateDailyTodoAchievement}. */
  public static final int OP_UPDATE_DAILY_TODO_ACHIEVEMENT = 0x0069;

  public static final int RESULT_OK = 0;
  public static final int RESULT_REJECTED = 1;

  private L010DailyTodoResetHandler() {}

  /** Read-only reuse of {@link DailyGrants#businessDay(Instant)} (06:00 CST boundary). */
  public static LocalDate businessDay(Instant instant) {
    return DailyGrants.businessDay(Objects.requireNonNull(instant, "instant"));
  }

  /** Runs daily-todo reset using system UTC clock and publishes {@code 0x8671} + {@code 0x0069}. */
  public static void handle(GameContext context, Session session) {
    handle(context, session, Clock.systemUTC());
  }

  /** Runs daily-todo reset with an explicit clock and publishes {@code 0x8671} + {@code 0x0069}. */
  public static void handle(GameContext context, Session session, Clock clock) {
    Clock effectiveClock = clock == null ? Clock.systemUTC() : clock;
    long owner = session.characterId();
    DailyMissionService service = createService(context, effectiveClock);
    if (service == null) {
      sendFailure(context, session);
      return;
    }
    int resultCode = executeReset(service, owner);
    context.sendPacket(session, resetResultPacket(resultCode));
    publishAchievement(context, session, service, owner);
  }

  /** Sends a rejected {@code 0x8671 (ResetDailyTodoResult)} packet without mutating state. */
  public static void sendFailure(GameContext context, Session session) {
    context.sendPacket(session, resetResultPacket(RESULT_REJECTED));
  }

  /** Builds S2C {@code 0x8671 (ResetDailyTodoResult)} payload. */
  public static Packet resetResultPacket(int resultCode) {
    return new Packet(
        OP_RESET_DAILY_TODO_RESULT,
        new PacketWriter().u32(resultCode).toByteArray());
  }

  /** Builds S2C {@code 0x0069 (UpdateDailyTodoAchievement)} payload. */
  public static Packet achievementPacket(DailyMissionService.Achievement achievement) {
    return new Packet(
        OP_UPDATE_DAILY_TODO_ACHIEVEMENT,
        new PacketWriter()
            .fieldTag("Achievement")
            .u16(ACHIEVEMENT_TYPE_TAG)
            .u32(achievement.dayPoint())
            .u32(achievement.weekPoint())
            .u32(achievement.weekReward())
            .u32(achievement.userResetCount())
            .u8(achievement.weeklyRewardReceived() ? 1 : 0)
            .toByteArray());
  }

  private static int executeReset(DailyMissionService service, long owner) {
    try {
      boolean resetApplied = service.resetDaily(owner);
      return resetApplied ? RESULT_OK : RESULT_REJECTED;
    } catch (IllegalArgumentException rejected) {
      LOG.debug("L010 daily todo reset rejected owner={} reason={}", owner, rejected.getMessage());
      return RESULT_REJECTED;
    } catch (SQLException failure) {
      LOG.warn("L010 daily todo reset SQL failure owner={}", owner, failure);
      return RESULT_REJECTED;
    }
  }

  private static void publishAchievement(
      GameContext context, Session session, DailyMissionService service, long owner) {
    try {
      DailyMissionService.Achievement snapshot = service.achievement(owner);
      context.sendPacket(session, achievementPacket(snapshot));
    } catch (SQLException failure) {
      LOG.warn("L010 failed to read achievement snapshot after reset owner={}", owner, failure);
    }
  }

  private static DailyMissionService createService(GameContext context, Clock clock) {
    try {
      Path root = Path.of(context.config().effectiveResourceRoot()).toAbsolutePath().normalize();
      return new DailyMissionService(context.database(), loadRules(root), clock);
    } catch (IOException failure) {
      LOG.warn("L010 daily todo rules unavailable", failure);
      return null;
    }
  }

  private static synchronized DailyMissionRules loadRules(Path resourceRoot) throws IOException {
    DailyMissionRules cached = CATALOGS.get(resourceRoot);
    if (cached == null) {
      if (CATALOGS.size() > MAX_CACHED_CATALOGS) {
        CATALOGS.clear();
      }
      cached = DailyMissionRules.load(resourceRoot);
      CATALOGS.put(resourceRoot, cached);
    }
    return cached;
  }
}
