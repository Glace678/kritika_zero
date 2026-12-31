/* 【模块职责】角色上线后只读水合师徒绑定、待审和平解约与强解惩罚倒计时并推送 0xBCA0。
 * 【上游入口与下游输出】L009ExtensionRegistrar.onCharacterOnline 调入；走 P12WaveStateDao.runRead，输出 0xBCA0 包。
 * 【线程模型与不变量】纯只读零写操作；无有效绑定/待审/惩罚时零下发，异常安全兜底不阻断登录流程。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改水合判定或时间格式后运行 L009MentorBreakProtocolTest。
 */

package org.jfzr.expansion.l009;

import java.time.Clock;
import java.util.function.Consumer;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.social.community.CommunityIdentity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L009MentorLoginHydrator {
  private static final Logger log = LoggerFactory.getLogger(L009MentorLoginHydrator.class);
  private static volatile Clock clockOverride;

  private L009MentorLoginHydrator() {}

  public static void setClockForTest(Clock testClock) {
    clockOverride = testClock;
  }

  public static boolean onCharacterOnline(GameContext ctx, Session session) {
    if (!L009MentorBreakRouter.isEnabled() || ctx == null || session == null) {
      return false;
    }
    P12WaveStateDao dao =
        new P12WaveStateDao(ctx.database(), P12WaveRouter.batchEngineFor(ctx.database()));
    return onCharacterOnline(dao, session, packet -> ctx.sendPacket(session, packet));
  }

  public static boolean onCharacterOnline(
      P12WaveStateDao dao, Session session, Consumer<Packet> sender) {
    if (!L009MentorBreakRouter.isEnabled()
        || dao == null
        || session == null
        || sender == null
        || session.characterId() <= 0) {
      return false;
    }
    L009MentorSnapshotEncoder.MentorSnapshot snapshot = readOnlineSnapshot(dao, session);
    if (snapshot == null || !snapshot.hasHydratableState()) {
      return false;
    }
    Packet packet = L009MentorSnapshotEncoder.encodeTotalMentoringPacket(snapshot);
    sender.accept(packet);
    return true;
  }

  private static L009MentorSnapshotEncoder.MentorSnapshot readOnlineSnapshot(
      P12WaveStateDao dao, Session session) {
    try {
      Clock override = clockOverride;
      long now =
          override != null
              ? override.instant().getEpochSecond()
              : L009MentorBreakEngine.nowEpochSecond();
      return dao.runRead(
          conn -> {
            boolean hasBinding = L009MentorSnapshotEncoder.tableExists(conn, "p12_mentor_binding");
            boolean hasPenalty = L009MentorSnapshotEncoder.tableExists(conn, "p12_mentor_penalty");
            if (!hasBinding && !hasPenalty) {
              return null;
            }
            CommunityIdentity actor = CommunityIdentity.owner(conn, session);
            L009MentorSnapshotEncoder.MentorSnapshot initial =
                L009MentorSnapshotEncoder.querySnapshot(conn, actor.characterId(), now, false);
            if (initial.activeBinding() == null) {
              return initial;
            }
            long oppId =
                initial.activeBinding().mentorId() == actor.characterId()
                    ? initial.activeBinding().apprenticeId()
                    : initial.activeBinding().mentorId();
            boolean oppOnline = L009MentorPushBootstrap.isCharacterOnline(oppId);
            if (!oppOnline) {
              return initial;
            }
            return new L009MentorSnapshotEncoder.MentorSnapshot(
                initial.characterId(),
                initial.activeBinding(),
                initial.opponent(),
                true,
                initial.penaltyExpireAt(),
                initial.graduateCount(),
                initial.graduated(),
                initial.nowEpochSeconds());
          });
    } catch (RuntimeException failure) {
      log.warn(
          "[L009] 上线师徒状态水合跳过 char={}: {}",
          session.characterId(),
          failure.getMessage());
      return null;
    }
  }
}
