/* 【模块职责】接管好友总览(0xA6B6)、申请列表(0x1803)与黑名单(0x2427)三查，执行防 IDOR 鉴权、单帧预算保护与异常错误回包。
 * 【上游入口与下游输出】GameHandler 路由分发调用；只读查询 FriendLedger 与 CommunityIdentity，经 L009FriendQueryCodec 回包，黑名单超限时补推 0x3BF5。
 * 【线程模型与不变量】无状态；全部走 P12WaveStateDao.runRead 事务不产生写锁；所有回包严格 <= 65,529B，编码/发包异常必回非零错误包不静默吞没。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动鉴权、预算裁剪或异常回包逻辑后运行 L009FriendQueriesAndPushTest 与 L009FrameBudgetAndCodecTest；置 -Djfzr.l009.enabled=false 可一键回退。
 */

package org.jfzr.expansion.l009;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.expansion.l009.L009FriendQueryFrameBudget.BoundedApplies;
import org.jfzr.expansion.l009.L009FriendQueryFrameBudget.BoundedBlocking;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12SocialService.OnlineCharacterPresence;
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

  private static final int ERROR_RESULT_CODE = 1;
  private static final Logger log = LoggerFactory.getLogger(L009FriendQueryHandler.class);

  private record FriendOverviewSnapshot(
      List<FriendRecord> friends, Optional<BestFriendSnapshot> bestFriend) {}

  private record ApplySnapshot(
      List<FriendApplyRecord> sent, List<FriendApplyRecord> received) {}

  private record BlockingSnapshot(
      CommunityIdentity actor, List<BlockingRecord> blocking) {}

  private record QueryOutcome(Packet reply, Runnable postSendAction) {}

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
    return handle(new P12WaveStateDao(ctx.database()), session, packet, ctx::sendPacket);
  }

  public static boolean handle(
      P12WaveStateDao dao,
      Session session,
      Packet packet,
      BiConsumer<Session, Packet> packetSender) {
    if (!isEnabled() || dao == null || packet == null || packetSender == null
        || !supports(packet.opcode())) {
      return false;
    }
    try {
      QueryOutcome outcome = executeQuery(dao, session, packet, true);
      packetSender.accept(session, outcome.reply());
      if (outcome.postSendAction() != null) {
        outcome.postSendAction().run();
      }
      return true;
    } catch (BusinessRejectionException rejected) {
      log.debug(
          "[l009] rejected friend query op=0x{} char={}: {}",
          Integer.toHexString(packet.opcode()),
          session == null ? -1 : session.characterId(),
          rejected.getMessage());
      return true;
    } catch (IllegalArgumentException ex) {
      log.warn(
          "[l009] failed friend query or outbound frame op=0x{} char={}: {}",
          Integer.toHexString(packet.opcode()),
          session == null ? -1 : session.characterId(),
          ex.getMessage());
      sendErrorReply(packetSender, session, packet.opcode());
      return true;
    }
  }

  public static Packet query(P12WaveStateDao dao, Session session, Packet packet) {
    return executeQuery(dao, session, packet, false).reply();
  }

  private static QueryOutcome executeQuery(
      P12WaveStateDao dao, Session session, Packet packet, boolean allowOverflowPush) {
    SocialBody.require(isEnabled(), "l009 disabled");
    SocialBody.require(dao != null && packet != null, "missing query context");
    int opcode = packet.opcode();
    SocialBody.require(supports(opcode), "unsupported friend query opcode");
    Packet business = SocialBody.businessPacket(session, packet);
    new SocialBody(business).done();
    if (opcode == OP_REQ_FRIEND_INFOS) {
      return new QueryOutcome(queryFriendInfos(dao, session), null);
    }
    if (opcode == OP_REQ_FRIEND_APPLY_INFOS) {
      return new QueryOutcome(queryFriendApplyInfos(dao, session), null);
    }
    return queryBlockingList(dao, session, allowOverflowPush);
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
    Map<Integer, OnlineCharacterPresence> liveMap =
        snapshotPresence(snapshot.friends(), P12SocialService.socialPresenceLookup());
    List<FriendRecord> bounded = L009FriendQueryFrameBudget.fitFriends(snapshot.friends(), liveMap);
    long latestUpdateMs = resolveLatestUpdateMs(snapshot);
    return L009FriendQueryCodec.encodeFriendInfos(
        0, bounded, fixedPresenceLookup(liveMap), latestUpdateMs);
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
    BoundedApplies bounded =
        L009FriendQueryFrameBudget.fitApplies(snapshot.sent(), snapshot.received());
    return L009FriendQueryCodec.encodeFriendApplyInfos(0, bounded.sent(), bounded.received());
  }

  private static QueryOutcome queryBlockingList(
      P12WaveStateDao dao, Session session, boolean allowOverflowPush) {
    BlockingSnapshot snapshot =
        dao.runRead(
            conn -> {
              CommunityIdentity actor = CommunityIdentity.owner(conn, session);
              List<BlockingRecord> blocking = FriendLedger.listBlocking(conn, actor.characterId());
              return new BlockingSnapshot(actor, blocking);
            });
    BoundedBlocking bounded = L009FriendQueryFrameBudget.partitionBlocking(snapshot.blocking());
    Packet reply = L009FriendQueryCodec.encodeBlockingList(0, bounded.firstSlice());
    Runnable postSend =
        buildOverflowPushAction(snapshot.actor(), bounded.overflow(), allowOverflowPush);
    return new QueryOutcome(reply, postSend);
  }

  private static Runnable buildOverflowPushAction(
      CommunityIdentity actor, List<BlockingRecord> overflow, boolean allowOverflowPush) {
    if (overflow.isEmpty()) {
      return null;
    }
    boolean canPush = allowOverflowPush && P12SocialService.hasSocialPacketPusher();
    log.warn(
        "[l009] 0x5D87 blocking list exceeded safe budget charId={} overflowCount={} push0x3BF5={}",
        actor.characterId(),
        overflow.size(),
        canPush);
    if (!canPush) {
      return null;
    }
    return () ->
        L009BlockListPartialPusher.pushChunks(
            actor.characterId(), actor.login(), actor.name(), overflow);
  }

  private static void sendErrorReply(
      BiConsumer<Session, Packet> packetSender, Session session, int requestOpcode) {
    Packet errorReply = buildErrorReply(requestOpcode);
    try {
      packetSender.accept(session, errorReply);
    } catch (RuntimeException fallbackFailure) {
      log.warn(
          "[l009] failed to send error reply reqOp=0x{} replyOp=0x{} char={}: {}",
          Integer.toHexString(requestOpcode),
          Integer.toHexString(errorReply.opcode()),
          session == null ? -1 : session.characterId(),
          fallbackFailure.getMessage());
    }
  }

  private static Packet buildErrorReply(int requestOpcode) {
    if (requestOpcode == OP_REQ_FRIEND_INFOS) {
      return L009FriendQueryCodec.encodeFriendInfos(ERROR_RESULT_CODE, List.of(), null, 0L);
    }
    if (requestOpcode == OP_REQ_FRIEND_APPLY_INFOS) {
      return L009FriendQueryCodec.encodeFriendApplyInfos(ERROR_RESULT_CODE, List.of(), List.of());
    }
    return L009FriendQueryCodec.encodeBlockingList(ERROR_RESULT_CODE, List.of());
  }

  private static Map<Integer, OnlineCharacterPresence> snapshotPresence(
      List<FriendRecord> friends, SocialPresenceLookup presence) {
    Map<Integer, OnlineCharacterPresence> map = new HashMap<>(friends.size() * 2 + 1);
    if (presence == null) {
      return map;
    }
    for (FriendRecord friend : friends) {
      presence
          .findOnlineCharacter(friend.characterId())
          .ifPresent(live -> map.put(friend.characterId(), live));
    }
    return map;
  }

  private static SocialPresenceLookup fixedPresenceLookup(
      Map<Integer, OnlineCharacterPresence> liveMap) {
    return new SocialPresenceLookup() {
      @Override
      public Optional<OnlineCharacterPresence> findOnlineCharacter(int characterId) {
        return Optional.ofNullable(liveMap.get(characterId));
      }

      @Override
      public boolean isAccountOnline(long accountId) {
        return false;
      }
    };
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
