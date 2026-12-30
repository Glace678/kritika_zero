/* 【模块职责】按原生好友、挚友和屏蔽协议解析真实身份，区分帐号与角色。
 * 【上游入口与下游输出】P12FriendMentorService 调入，0xD2A3/0xA682/0x65EF 等通过 FriendLedger 提交。
 * 【线程模型与不变量】每包单个 DAO 事务，提交后才暴露成功字段；空包命令只允许唯一已有目标。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改关系流程前核对 C2S 与应答的字段差异，运行 ZenithSocialRegression。
 */

package org.jfzr.social.community;

import static org.jfzr.feature.P12FriendMentorService.*;
import static org.jfzr.social.community.FriendLedger.*;
import static org.jfzr.social.community.SocialBody.require;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12SocialService.OnlineCharacterPresence;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class FriendRequests {
  private final Connection connection;
  private final CommunityIdentity actor;
  private final FriendLedger ledger;
  private final Map<String, Object> fields = new HashMap<>();
  private final List<Runnable> postCommitPushes = new ArrayList<>();

  private FriendRequests(Connection connection, CommunityIdentity actor) {
    this.connection = connection;
    this.actor = actor;
    this.ledger = new FriendLedger(connection, actor);
  }

  private record CommitResult(Map<String, Object> fields, List<Runnable> pushes) {}

  public static void apply(
      P12WaveStateDao dao, int characterId, Session session, Packet packet, Map<String, Object> reply) {
    try {
      CommitResult committed = dao.runAtomic(true, connection -> {
        CommunityIdentity actor = CommunityIdentity.owner(connection, session);
        require(characterId == actor.characterId(), "character changed during operation");
        FriendRequests requests = new FriendRequests(connection, actor);
        requests.dispatch(packet.opcode(), new SocialBody(packet));
        return new CommitResult(requests.fields, List.copyOf(requests.postCommitPushes));
      });
      reply.putAll(committed.fields());
      for (Runnable push : committed.pushes()) {
        push.run();
      }
    } catch (BusinessRejectionException rejected) {
      SocialBody.reject(packet, reply);
    }
  }

  private void dispatch(int opcode, SocialBody body) throws SQLException {
    switch (opcode) {
      case OP_UPDATE_FRIEND_OPTION -> {
        boolean deny = body.bit();
        body.done();
        ledger.denyInvites(deny);
      }
      case OP_ADD_BEST_FRIEND, OP_RESP_ADD_BEST_FRIEND, OP_CANCEL_BEST_FRIEND, OP_SEARCH_ACCOUNT ->
          bestIdentity(opcode, body);
      case OP_UPDATE_BEST_MEMO, OP_SEND_BEST_PRESENT, OP_RECV_BEST_PRESENT -> bestUpdate(opcode, body);
      case OP_BEST_STACK_INFO, OP_BEST_STACK_COMPLETE -> stack(opcode, body);
      default -> playerRequest(opcode, body);
    }
  }

  private void bestIdentity(int opcode, SocialBody body) throws SQLException {
    String target;
    long claimed = 0;
    int accept = 0;
    if (opcode == OP_RESP_ADD_BEST_FRIEND) {
      accept = body.number();
      require(accept >= 0 && accept <= 2, "unrecognised reply type");
      claimed = body.oid();
      target = body.id();
      fields.put("AcceptType", accept);
    } else if (opcode == OP_CANCEL_BEST_FRIEND) {
      target = ledger.uniqueBest();
    } else {
      target = body.id();
      if (opcode == OP_ADD_BEST_FRIEND) {
        claimed = body.oid();
      }
    }
    body.done();
    long accountId = accountFields(target);
    require(claimed == 0 || claimed == accountId, "account identity mismatch");
    if (opcode == OP_SEARCH_ACCOUNT) {
      return;
    }
    if (opcode == OP_CANCEL_BEST_FRIEND) {
      ledger.removeBestFriend(target, accountId);
      return;
    }
    if (opcode == OP_RESP_ADD_BEST_FRIEND) {
      if (accept == 0) {
        ledger.declineIncomingInvite(BEST, target, accountId, 0);
        return;
      }
      ledger.requireIncomingInvite(BEST, accountId, 0);
      ledger.requireNotMutuallyBlocked(BEST, accountId, 0);
    } else if (opcode == OP_ADD_BEST_FRIEND) {
      ledger.requireInvitationsAllowed(accountId, 0);
    }
    ledger.save(target, BEST);
  }

  private long accountFields(String target) throws SQLException {
    long accountId = CommunityIdentity.account(connection, target);
    require(accountId != actor.accountId(), "self relationship");
    fields.put("TargetAccountId", target);
    fields.put("TargetOidAccount", accountId);
    fields.put("RequesterAccountId", actor.login());
    fields.put("RequesterOidAccount", actor.accountId());
    return accountId;
  }

  private void bestUpdate(int opcode, SocialBody body) throws SQLException {
    String target = opcode == OP_SEND_BEST_PRESENT ? ledger.uniqueBest() : body.id();
    long account = accountFields(target);
    if (opcode == OP_UPDATE_BEST_MEMO) {
      String memo = body.text();
      body.done();
      ledger.memo(target, BEST, memo);
      fields.put("Memo", memo);
      return;
    }
    body.done();
    int giftCount = ledger.gift(target, account, 0, opcode == OP_RECV_BEST_PRESENT);
    fields.put("GiftCount", giftCount);
    String requesterLogin = actor.login();
    postCommitPushes.add(() -> FriendPushBridge.pushBestFriendGiftCount(
        account, target, requesterLogin, giftCount));
  }

  private void stack(int opcode, SocialBody body) throws SQLException {
    String eventId = body.id();
    if (opcode == OP_BEST_STACK_COMPLETE) {
      body.positive();
      body.done();
      throw new BusinessRejectionException("no authoritative stack reward settlement");
    }
    body.done();
    String sql = "SELECT progress_value FROM p12_event_progress WHERE character_id=? AND event_key=?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, actor.characterId());
      statement.setString(2, "best_friend_stack:" + eventId);
      try (ResultSet rows = statement.executeQuery()) {
        fields.put("BestFriendStackCount", rows.next() ? rows.getInt(1) : 0);
      }
    }
  }

  private void playerRequest(int opcode, SocialBody body) throws SQLException {
    int response = 0;
    if (opcode == OP_RESPONSE_ADD_FRIEND) {
      response = body.number();
      require(response >= 0 && response <= 2, "unrecognised reply type");
      fields.put("Type", response);
    }
    String name = body.id();
    if (opcode == OP_CHANGE_BLOCKING) {
      fields.put("ChangeType", body.id());
    }
    boolean memo = opcode == OP_CHANGE_MEMO || opcode == OP_CHANGE_BLOCKING;
    if (memo) {
      fields.put("Memo", body.text());
    } else if (opcode != OP_ADD_BLOCKING && opcode != OP_DELETE_BLOCKING) {
      require(actor.name().equals(body.id()), "not the requesting character");
    }
    body.done();
    CommunityIdentity target = CommunityIdentity.player(connection, name);
    require(target.accountId() != actor.accountId(), "self relationship");
    fields.put("TargetPlayerId", target.name());
    fields.put("RequesterPlayerId", actor.name());
    fields.put("CharacterName", name);
    fields.put("ClassName", target.className());
    fields.put("Level", target.level());
    fields.put("OidPlayer", target.characterId());
    fields.put("OidAccount", target.accountId());
    applyPlayer(opcode, response, target);
  }

  private void applyPlayer(int opcode, int response, CommunityIdentity target) throws SQLException {
    String name = target.name();
    String actorName = actor.name();
    int targetCharId = target.characterId();
    switch (opcode) {
      case OP_ADD_FRIEND -> {
        ledger.requireInvitationsAllowed(target.accountId(), targetCharId);
        long oidApply = ledger.save(name, FRIEND);
        fields.put("OidFriend_Apply", oidApply);
        postCommitPushes.add(
            () -> FriendPushBridge.pushChangeFriendApplyInfo(targetCharId, oidApply, 1, actorName));
      }
      case OP_RESPONSE_ADD_FRIEND -> {
        if (response == 0) {
          ledger.declineIncomingInvite(FRIEND, name, target.accountId(), targetCharId);
          postCommitPushes.add(
              () -> FriendPushBridge.pushChangeFriendApplyInfo(targetCharId, 0L, 0, actorName));
        } else {
          ledger.requireIncomingInvite(FRIEND, target.accountId(), targetCharId);
          ledger.requireNotMutuallyBlocked(FRIEND, target.accountId(), targetCharId);
          ledger.save(name, FRIEND);
          populateAcceptedFriendInfo(target);
          postCommitPushes.add(() -> FriendPushBridge.pushChangeFriendInfo(
              targetCharId, actorName, "Add", "", true, 0L));
        }
      }
      case OP_ADD_BLOCKING -> {
        fields.put("OidFriend_Block", ledger.save(name, BLOCKED));
        ledger.clearFriendlyRelationsOnBlock(target);
        ledger.breakPendingMentorApplications(target.accountId());
      }
      case OP_DELETE_FRIEND -> {
        ledger.removeFriend(target);
        postCommitPushes.add(() -> FriendPushBridge.pushChangeFriendInfo(
            targetCharId, actorName, "Delete", "", false, 0L));
      }
      case OP_CANCEL_ADD_FRIEND -> ledger.cancelPendingFriend(target);
      case OP_DELETE_BLOCKING -> ledger.remove(name, BLOCKED);
      case OP_CHANGE_MEMO -> ledger.memo(name, FRIEND, (String) fields.get("Memo"));
      case OP_CHANGE_BLOCKING ->
          fields.put("OidFriend_Block", ledger.memo(name, BLOCKED, (String) fields.get("Memo")));
      case OP_SEND_PRESENT, OP_RECEIVE_PRESENT -> {
        boolean receive = opcode == OP_RECEIVE_PRESENT;
        ledger.gift(name, target.accountId(), targetCharId, receive);
        fields.put(receive ? "ReceiverPlayerId" : "SenderPlayerId", actorName);
        fields.put("CanSend", receive);
      }
      default -> throw new BusinessRejectionException("unrecognised friend operation");
    }
  }

  private void populateAcceptedFriendInfo(CommunityIdentity target) throws SQLException {
    Optional<FriendQueries.RelationMeta> meta = ledger.findRelationMeta(target.name(), FRIEND);
    Optional<OnlineCharacterPresence> live =
        P12SocialService.socialPresenceLookup().findOnlineCharacter(target.characterId());
    fields.put("Memo", meta.map(FriendQueries.RelationMeta::memo).orElse(""));
    fields.put("OnLine", live.isPresent());
    fields.put("ChannelId", live.map(OnlineCharacterPresence::channelId).orElse(""));
    fields.put("ChannelName", live.map(OnlineCharacterPresence::channelName).orElse(""));
    fields.put("CurrentStageID", live.map(OnlineCharacterPresence::currentStageId).orElse(""));
    fields.put("IsParty", live.map(OnlineCharacterPresence::inParty).orElse(false));
    fields.put("RankValue1", 0L);
    fields.put("RankValue2", 0L);
    fields.put("LastUpdateDate", meta.map(FriendQueries.RelationMeta::updatedAt).orElse(0L));
    fields.put("PvpGradeNumber", live.map(OnlineCharacterPresence::pvpGradeNumber).orElse(0));
    fields.put("OidFriend_Present_Send", 0L);
    fields.put("PresentSendDateTime", 0L);
    fields.put("OidFriend_Present_Receive", 0L);
    fields.put("IsOvercome", false);
  }
}
