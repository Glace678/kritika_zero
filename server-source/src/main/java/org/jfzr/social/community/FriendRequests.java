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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.expansion.l009.L009FriendQuotaAndFrameGuard;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12SocialService.OnlineCharacterPresence;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class FriendRequests {
  private static final int ACCOUNT_PROGRESS_SCOPE_ID = 0;
  private static final String STACK_PREFIX = "best_friend_stack:";
  private static final String STACK_ACCT_PREFIX = "best_friend_stack_acct:";
  private static final String STACK_CLAIMED_PREFIX = "best_friend_stack_claimed:";
  private static final String STACK_CLAIMED_ACCT_PREFIX = "best_friend_stack_claimed_acct:";
  private static final String DEFAULT_STACK_EVENT_ID = "default";
  private static final int MAX_FRIENDSHIP_POINTS = 30_000;

  private record RewardSpec(long gold, int points, Map<String, Integer> items) {}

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
    if (opcode == OP_CANCEL_BEST_FRIEND) {
      cancelBestFriend(target);
      return;
    }
    long accountId = accountFields(target);
    require(claimed == 0 || claimed == accountId, "account identity mismatch");
    if (opcode == OP_SEARCH_ACCOUNT) {
      return;
    }
    if (opcode == OP_RESP_ADD_BEST_FRIEND) {
      if (accept == 0) {
        ledger.declineIncomingInvite(BEST, target, accountId, 0);
        return;
      }
      ledger.requireIncomingInvite(BEST, accountId, 0);
      ledger.requireNotMutuallyBlocked(accountId);
    } else if (opcode == OP_ADD_BEST_FRIEND) {
      ledger.requireInvitationsAllowed(accountId, 0);
    }
    ledger.insertOnce(target, BEST);
  }

  private void cancelBestFriend(String target) throws SQLException {
    OptionalLong targetAccountId = CommunityIdentity.findAccountAnyStatus(connection, target);
    if (targetAccountId.isPresent()) {
      require(targetAccountId.getAsLong() != actor.accountId(), "self relationship");
    }
    fields.put("TargetAccountId", target);
    fields.put("TargetOidAccount", targetAccountId.orElse(0L));
    fields.put("RequesterAccountId", actor.login());
    fields.put("RequesterOidAccount", actor.accountId());
    ledger.removeBestFriendAnyStatus(target, targetAccountId);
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
      String memo = body.memo();
      body.done();
      ledger.memo(target, BEST, memo);
      fields.put("Memo", memo);
      return;
    }
    body.done();
    boolean receive = opcode == OP_RECV_BEST_PRESENT;
    int giftCount = ledger.gift(target, account, 0, receive);
    advanceBestFriendStack();
    if (receive) {
      settleOptionalReward(resolvePresentReward(true));
    }
    fields.put("GiftCount", giftCount);
    String requesterLogin = actor.login();
    postCommitPushes.add(() -> FriendPushBridge.pushBestFriendGiftCount(
        account, target, requesterLogin, giftCount));
  }

  private void stack(int opcode, SocialBody body) throws SQLException {
    String eventId = body.id();
    if (opcode == OP_BEST_STACK_COMPLETE) {
      int targetTier = body.positive();
      body.done();
      claimBestFriendStack(eventId, targetTier);
      return;
    }
    body.done();
    fields.put(
        "BestFriendStackCount",
        ledger.readAccountStackProgress(
            ACCOUNT_PROGRESS_SCOPE_ID, accountStackKey(eventId), STACK_PREFIX + eventId));
    fields.put("RewardStackList", encodeClaimedStackTiers(eventId));
  }

  private void claimBestFriendStack(String eventId, int targetTier) throws SQLException {
    RewardSpec reward = resolveStackReward(eventId, targetTier);
    require(reward != null, "missing_stack_reward_config");
    int stackCount = ledger.readAccountStackProgress(
        ACCOUNT_PROGRESS_SCOPE_ID, accountStackKey(eventId), STACK_PREFIX + eventId);
    require(stackCount >= targetTier, "stack_count_insufficient");
    claimTierOnce(eventId, targetTier);
    settleReward(reward);
    fields.put("RewardStackCount", targetTier);
  }

  private void claimTierOnce(String eventId, int targetTier) throws SQLException {
    String legacyKey = STACK_CLAIMED_PREFIX + eventId + ":" + targetTier;
    require(!ledger.hasAccountProgress(legacyKey), "stack_reward_already_claimed");
    String accountKey = accountClaimedPrefix(eventId) + targetTier;
    require(
        ledger.claimProgressOnce(ACCOUNT_PROGRESS_SCOPE_ID, accountKey),
        "stack_reward_already_claimed");
    int anchor = ledger.accountStackAnchor();
    require(ledger.claimProgressOnce(anchor, legacyKey), "stack_reward_already_claimed");
  }

  private ContainerPayload encodeClaimedStackTiers(String eventId) throws SQLException {
    Set<Integer> tiers = ledger.listAccountClaimedStackTiers(
        ACCOUNT_PROGRESS_SCOPE_ID, accountClaimedPrefix(eventId), STACK_CLAIMED_PREFIX + eventId + ":");
    List<byte[]> items = new ArrayList<>(tiers.size());
    for (int tier : tiers) {
      items.add(new PacketWriter().u32(tier).toByteArray());
    }
    return ContainerPayload.arrayOf(items, 0);
  }

  private void advanceBestFriendStack() throws SQLException {
    int anchor = ledger.accountStackAnchor();
    Set<String> eventIds = resolveActiveStackEventIds();
    for (String eventId : eventIds) {
      String accountKey = accountStackKey(eventId);
      String legacyKey = STACK_PREFIX + eventId;
      int current = ledger.readAccountStackProgress(ACCOUNT_PROGRESS_SCOPE_ID, accountKey, legacyKey);
      require(current < Integer.MAX_VALUE, "gift count overflow");
      int next = current + 1;
      ledger.writeProgress(ACCOUNT_PROGRESS_SCOPE_ID, accountKey, next);
      ledger.writeProgress(anchor, legacyKey, next);
    }
  }

  private String accountStackKey(String eventId) {
    return STACK_ACCT_PREFIX + actor.accountId() + ":" + eventId;
  }

  private String accountClaimedPrefix(String eventId) {
    return STACK_CLAIMED_ACCT_PREFIX + actor.accountId() + ":" + eventId + ":";
  }

  private Set<String> resolveActiveStackEventIds() throws SQLException {
    Set<String> ids = new LinkedHashSet<>();
    collectConfiguredStackEvents(ids);
    if (ids.isEmpty()) {
      String configured = readSetting("best_friend_stack_event_id");
      boolean hasConfigured = configured != null && !configured.isBlank();
      ids.add(hasConfigured ? configured.trim() : DEFAULT_STACK_EVENT_ID);
    }
    return ids;
  }

  private void collectConfiguredStackEvents(Set<String> ids) throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_event_config")) {
      return;
    }
    long now = System.currentTimeMillis();
    String sql = """
        SELECT event_key FROM p12_event_config
        WHERE enabled=1 AND substr(event_key,1,?)=?
          AND (start_at<=0 OR start_at<=?) AND (end_at<=0 OR end_at>=?)
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, STACK_PREFIX.length());
      statement.setString(2, STACK_PREFIX);
      statement.setLong(3, now);
      statement.setLong(4, now);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          String id = rows.getString(1).substring(STACK_PREFIX.length()).trim();
          if (!id.isEmpty()) {
            ids.add(id);
          }
        }
      }
    }
  }

  private RewardSpec resolvePresentReward(boolean best) throws SQLException {
    String key = best ? "best_friend_present_reward" : "friend_present_reward";
    return parseRewardSpec(readSetting(key));
  }

  private RewardSpec resolveStackReward(String eventId, int targetTier) throws SQLException {
    String key = "best_friend_stack_reward:" + eventId + ":" + targetTier;
    return parseRewardSpec(readSetting(key));
  }

  private String readSetting(String key) throws SQLException {
    if (!TradeModels.tableExists(connection, "gameplay_setting")) {
      return null;
    }
    String sql = "SELECT value FROM gameplay_setting WHERE key=? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, key);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private static RewardSpec parseRewardSpec(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    long[] gold = {0L};
    int[] points = {0};
    Map<String, Integer> items = new LinkedHashMap<>();
    for (String entry : raw.split(",")) {
      if (!applyRewardToken(entry.trim(), gold, points, items)) {
        return null;
      }
    }
    if (gold[0] == 0L && points[0] == 0 && items.isEmpty()) {
      return null;
    }
    return new RewardSpec(gold[0], points[0], items);
  }

  private static boolean applyRewardToken(
      String entry, long[] gold, int[] points, Map<String, Integer> items) {
    String[] parts = entry.split(":");
    if (parts.length < 2) {
      return false;
    }
    String kind = parts[0].trim();
    try {
      if ("gold".equals(kind) && parts.length == 2) {
        long amount = Long.parseLong(parts[1].trim());
        if (amount <= 0) {
          return false;
        }
        gold[0] = Math.addExact(gold[0], amount);
        return true;
      }
      if ("points".equals(kind) && parts.length == 2) {
        int amount = Integer.parseInt(parts[1].trim());
        if (amount <= 0) {
          return false;
        }
        points[0] = Math.addExact(points[0], amount);
        return true;
      }
      if ("item".equals(kind) && (parts.length == 2 || parts.length == 3)) {
        String itemId = parts[1].trim();
        int count = parts.length == 3 ? Integer.parseInt(parts[2].trim()) : 1;
        if (itemId.isEmpty() || count <= 0) {
          return false;
        }
        items.merge(itemId, count, Math::addExact);
        return true;
      }
      return false;
    } catch (NumberFormatException | ArithmeticException invalid) {
      return false;
    }
  }

  private void settleOptionalReward(RewardSpec reward) throws SQLException {
    if (reward != null) {
      settleReward(reward);
    }
  }

  private void settleReward(RewardSpec reward) throws SQLException {
    if (reward.gold() > 0L) {
      String sql = "UPDATE game_character SET gold=gold+? WHERE id=? AND delete_at IS NULL AND gold+?<=2147483647";
      try (PreparedStatement statement = connection.prepareStatement(sql)) {
        statement.setLong(1, reward.gold());
        statement.setInt(2, actor.characterId());
        statement.setLong(3, reward.gold());
        require(statement.executeUpdate() == 1, "gold_settlement_failed");
      }
      fields.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    if (reward.points() > 0) {
      String sql = """
          INSERT INTO p12_event_progress(character_id,event_key,progress_value,updated_at)
          VALUES(?,'friendship_points',MIN(?,?),?)
          ON CONFLICT(character_id,event_key) DO UPDATE SET
            progress_value=MIN(?,progress_value+?),updated_at=excluded.updated_at
          """;
      try (PreparedStatement statement = connection.prepareStatement(sql)) {
        statement.setInt(1, actor.characterId());
        statement.setInt(2, MAX_FRIENDSHIP_POINTS);
        statement.setInt(3, reward.points());
        statement.setLong(4, System.currentTimeMillis());
        statement.setInt(5, MAX_FRIENDSHIP_POINTS);
        statement.setInt(6, reward.points());
        statement.executeUpdate();
      }
    }
    if (!reward.items().isEmpty()) {
      List<FeatureDb.InventoryChange> granted = new ArrayList<>();
      for (Map.Entry<String, Integer> entry : reward.items().entrySet()) {
        granted.addAll(grantRewardItem(entry.getKey(), entry.getValue()));
      }
      fields.put(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY, List.copyOf(granted));
    }
  }

  private List<FeatureDb.InventoryChange> grantRewardItem(String itemId, int count) throws SQLException {
    try {
      return RewardInventory.give(connection, actor.characterId(), itemId, count);
    } catch (RewardInventory.Full full) {
      throw new BusinessRejectionException("inventory_full");
    } catch (IllegalArgumentException invalid) {
      throw new BusinessRejectionException("invalid_reward_item");
    } catch (SQLException sqlFailure) {
      throw sqlFailure;
    } catch (Exception failure) {
      throw new SQLException("reward_item_grant_failed", failure);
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
      fields.put("Memo", body.memo());
    } else if (opcode != OP_ADD_BLOCKING && opcode != OP_DELETE_BLOCKING) {
      require(actor.name().equals(body.id()), "not the requesting character");
    }
    body.done();
    if (opcode == OP_DELETE_FRIEND || opcode == OP_CANCEL_ADD_FRIEND || opcode == OP_DELETE_BLOCKING) {
      cleanupPlayerRelation(opcode, name);
      return;
    }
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

  private void cleanupPlayerRelation(int opcode, String name) throws SQLException {
    require(!actor.name().equals(name), "self relationship");
    fields.put("TargetPlayerId", name);
    fields.put("RequesterPlayerId", actor.name());
    fields.put("CharacterName", name);
    switch (opcode) {
      case OP_DELETE_FRIEND -> {
        OptionalInt activePeer = ledger.findActivePeerCharacterId(name);
        ledger.removeFriendByName(name);
        if (activePeer.isPresent()) {
          int peerCharId = activePeer.getAsInt();
          String actorName = actor.name();
          postCommitPushes.add(() -> FriendPushBridge.pushChangeFriendInfo(
              peerCharId, actorName, "Delete", "", false, 0L));
        }
      }
      case OP_CANCEL_ADD_FRIEND -> ledger.cancelPendingFriendByName(name);
      case OP_DELETE_BLOCKING -> ledger.remove(name, BLOCKED);
      default -> throw new BusinessRejectionException("unrecognised friend operation");
    }
  }

  private void applyPlayer(int opcode, int response, CommunityIdentity target) throws SQLException {
    String name = target.name();
    String actorName = actor.name();
    int targetCharId = target.characterId();
    switch (opcode) {
      case OP_ADD_FRIEND -> {
        ledger.requireInvitationsAllowed(target.accountId(), targetCharId);
        enforceFriendApplyGuards(name);
        long oidApply = ledger.insertOnce(name, FRIEND);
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
          ledger.requireNotMutuallyBlocked(target.accountId());
          ledger.insertOnce(name, FRIEND);
          populateAcceptedFriendInfo(target);
          postCommitPushes.add(() -> FriendPushBridge.pushChangeFriendInfo(
              targetCharId, actorName, "Add", "", true, 0L));
        }
      }
      case OP_ADD_BLOCKING -> {
        fields.put("OidFriend_Block", ledger.save(name, BLOCKED));
        ledger.clearFriendlyRelationsOnBlock(target);
        ledger.breakMentorBindings(target.accountId());
      }
      case OP_CHANGE_MEMO -> ledger.memo(name, FRIEND, (String) fields.get("Memo"));
      case OP_CHANGE_BLOCKING ->
          fields.put("OidFriend_Block", ledger.memo(name, BLOCKED, (String) fields.get("Memo")));
      case OP_SEND_PRESENT, OP_RECEIVE_PRESENT -> {
        boolean receive = opcode == OP_RECEIVE_PRESENT;
        ledger.gift(name, target.accountId(), targetCharId, receive);
        if (receive) {
          settleOptionalReward(resolvePresentReward(false));
        }
        fields.put(receive ? "ReceiverPlayerId" : "SenderPlayerId", actorName);
        fields.put("CanSend", receive && ledger.canSendPresentToday(targetCharId));
      }
      default -> throw new BusinessRejectionException("unrecognised friend operation");
    }
  }

  private void enforceFriendApplyGuards(String targetName) throws SQLException {
    if (!L009FriendQuotaAndFrameGuard.isEnabled()) {
      return;
    }
    long now = System.currentTimeMillis();
    if (L009FriendQuotaAndFrameGuard.countIncomingPending(connection, targetName)
        >= L009FriendQuotaAndFrameGuard.MAX_INCOMING_PENDING) {
      L009FriendQuotaAndFrameGuard.purgeExpiredPendingApplies(connection, now);
    }
    L009FriendQuotaAndFrameGuard.checkIncomingPendingQuota(connection, targetName);
    L009FriendQuotaAndFrameGuard.checkAndRecordApplyRate(
        connection, actor.characterId(), targetName, now);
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
    fields.put(
        "LastUpdateDate",
        FriendPushBridge.toAppleMicrosFromMillis(
            meta.map(FriendQueries.RelationMeta::updatedAt).orElse(0L)));
    fields.put("PvpGradeNumber", live.map(OnlineCharacterPresence::pvpGradeNumber).orElse(0));
    fields.put("OidFriend_Present_Send", 0L);
    fields.put("PresentSendDateTime", 0L);
    fields.put("OidFriend_Present_Receive", 0L);
    fields.put("IsOvercome", false);
  }
}
