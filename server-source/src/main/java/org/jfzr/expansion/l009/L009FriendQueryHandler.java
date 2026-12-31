/* 【模块职责】接管好友总览(0xA6B6)、申请列表(0x1803)与黑名单(0x2427)三查，执行防 IDOR 会话鉴权与只读数据库读取。
 * 【上游入口与下游输出】GameHandler 路由分发调用；只读查询 FriendLedger 与 CommunityIdentity，经 L009FriendQueryCodec 回包。
 * 【线程模型与不变量】无状态；全部走 P12WaveStateDao.runRead 事务不产生写锁，仅返回当前会话绑定角色的自有数据。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动鉴权或查询逻辑后运行 L009FriendQueriesAndPushTest；置 -Djfzr.l009.enabled=false 可一键回退。
 */

package org.jfzr.expansion.l009;

import java.util.List;
import java.util.Optional;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12SocialService.SocialPresenceLookup;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.social.community.CommunityIdentity;
import org.jfzr.social.community.FriendLedger;
import org.jfzr.social.community.FriendQueries.BestFriendSnapshot;
import org.jfzr.social.community.FriendQueries.BlockingRecord;
import org.jfzr.social.community.FriendQueries.FriendApplyRecord;
import org.jfzr.social.community.FriendQueries.FriendRecord;
import org.jfzr.social.community.SocialBody;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Standalone L009 handler for RequestFriendInfos (0xA6B6), RequestFriendApplyInfos (0x1803),
 * and RequestBlockingList (0x2427).
 */
public final class L009FriendQueryHandler {
  public static final int OP_REQ_FRIEND_INFOS = P12FriendMentorService.OP_REQ_FRIEND_INFOS;
  public static final int OP_REQ_FRIEND_APPLY_INFOS =
      P12FriendMentorService.OP_REQ_FRIEND_APPLY_INFOS;
  public static final int OP_REQ_BLOCKING_LIST = P12FriendMentorService.OP_REQ_BLOCKING_LIST;

  private static final Logger log = LoggerFactory.getLogger(L009FriendQueryHandler.class);

  private record FriendOverviewSnapshot(
      List<FriendRecord> friends, Optional<BestFriendSnapshot> bestFriend) {}

  private record ApplySnapshot(
      List<FriendApplyRecord> sent, List<FriendApplyRecord> received) {}

  private L009FriendQueryHandler() {}

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty("jfzr.l009.enabled", "true"));
  }

  public static boolean supports(int opcode) {
    return opcode == OP_REQ_FRIEND_INFOS
        || opcode == OP_REQ_FRIEND_APPLY_INFOS
        || opcode == OP_REQ_BLOCKING_LIST;
  }

  public static int[] supportedOpcodes() {
    return new int[] {OP_REQ_FRIEND_INFOS, OP_REQ_FRIEND_APPLY_INFOS, OP_REQ_BLOCKING_LIST};
  }

  public static boolean handle(GameContext ctx, Session session, Packet packet) {
    if (!isEnabled() || ctx == null || packet == null || !supports(packet.opcode())) {
      return false;
    }
    try {
      P12WaveStateDao dao = new P12WaveStateDao(ctx.database());
      Packet reply = query(dao, session, packet);
      ctx.sendPacket(session, reply);
      return true;
    } catch (BusinessRejectionException | IllegalArgumentException rejected) {
      log.debug(
          "[l009] rejected friend query op=0x{} char={}: {}",
          Integer.toHexString(packet.opcode()),
          session == null ? -1 : session.characterId(),
          rejected.getMessage());
      return true;
    }
  }

  public static Packet query(P12WaveStateDao dao, Session session, Packet packet) {
    SocialBody.require(isEnabled(), "l009 disabled");
    SocialBody.require(dao != null && packet != null, "missing query context");
    int opcode = packet.opcode();
    SocialBody.require(supports(opcode), "unsupported friend query opcode");
    Packet business = SocialBody.businessPacket(session, packet);
    new SocialBody(business).done();
    if (opcode == OP_REQ_FRIEND_INFOS) {
      return queryFriendInfos(dao, session);
    }
    if (opcode == OP_REQ_FRIEND_APPLY_INFOS) {
      return queryFriendApplyInfos(dao, session);
    }
    return queryBlockingList(dao, session);
  }

  private static Packet queryFriendInfos(P12WaveStateDao dao, Session session) {
    FriendOverviewSnapshot snapshot =
        dao.runRead(
            conn -> {
              CommunityIdentity actor = CommunityIdentity.owner(conn, session);
              List<FriendRecord> friends = FriendLedger.listFriends(conn, actor.characterId());
              Optional<BestFriendSnapshot> best =
                  FriendLedger.findBestFriendSnapshot(conn, actor.accountId());
              return new FriendOverviewSnapshot(friends, best);
            });
    SocialPresenceLookup presence = P12SocialService.socialPresenceLookup();
    long latestUpdateMs = resolveLatestUpdateMs(snapshot);
    return L009FriendQueryCodec.encodeFriendInfos(0, snapshot.friends(), presence, latestUpdateMs);
  }

  private static Packet queryFriendApplyInfos(P12WaveStateDao dao, Session session) {
    ApplySnapshot snapshot =
        dao.runRead(
            conn -> {
              CommunityIdentity actor = CommunityIdentity.owner(conn, session);
              List<FriendApplyRecord> incoming =
                  FriendLedger.listIncomingFriendApplies(conn, actor.name());
              List<FriendApplyRecord> outgoing =
                  FriendLedger.listOutgoingFriendApplies(conn, actor.characterId(), actor.name());
              return new ApplySnapshot(outgoing, incoming);
            });
    return L009FriendQueryCodec.encodeFriendApplyInfos(0, snapshot.sent(), snapshot.received());
  }

  private static Packet queryBlockingList(P12WaveStateDao dao, Session session) {
    List<BlockingRecord> blocking =
        dao.runRead(
            conn -> {
              CommunityIdentity actor = CommunityIdentity.owner(conn, session);
              return FriendLedger.listBlocking(conn, actor.characterId());
            });
    return L009FriendQueryCodec.encodeBlockingList(0, blocking);
  }

  private static long resolveLatestUpdateMs(FriendOverviewSnapshot snapshot) {
    long latest = snapshot.bestFriend().map(BestFriendSnapshot::updatedAt).orElse(0L);
    for (FriendRecord friend : snapshot.friends()) {
      if (friend.updatedAt() > latest) {
        latest = friend.updatedAt();
      }
    }
    return latest > 0L ? latest : System.currentTimeMillis();
  }
}
