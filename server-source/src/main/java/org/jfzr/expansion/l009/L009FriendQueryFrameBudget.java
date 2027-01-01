/* 【模块职责】为好友总览(0x07F6)、申请列表(0x54EF)与黑名单(0x5D87)回包提供 60,000B/65,529B 字节预算裁剪与单条脏数据兜底。
 * 【上游入口与下游输出】L009FriendQueryHandler 调用；输入原始查询快照与在线态映射，输出满足单帧上限的裁剪列表及黑名单溢出分片。
 * 【线程模型与不变量】无状态纯函数；所有输出编码后严格 <= 60,000B <= 65,529B，超长备注优先平滑截断并记录 WARN 日志。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整预算裁剪策略后运行 L009FrameBudgetAndCodecTest 与 L009FriendQueriesAndPushTest。
 */

package org.jfzr.expansion.l009;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.feature.P12SocialService.OnlineCharacterPresence;
import org.jfzr.social.community.FriendQueries.BlockingRecord;
import org.jfzr.social.community.FriendQueries.FriendApplyRecord;
import org.jfzr.social.community.FriendQueries.FriendRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class L009FriendQueryFrameBudget {
  static final int SAFE_FRAME_BUDGET =
      L009FriendQuotaAndFrameGuard.DEFAULT_SAFE_FRAME_PAYLOAD_BYTES;

  private static final Logger log = LoggerFactory.getLogger(L009FriendQueryFrameBudget.class);

  record BoundedApplies(List<FriendApplyRecord> sent, List<FriendApplyRecord> received) {}

  record BoundedBlocking(List<BlockingRecord> firstSlice, List<BlockingRecord> overflow) {}

  private L009FriendQueryFrameBudget() {}

  static List<FriendRecord> fitFriends(
      List<FriendRecord> friends, Map<Integer, OnlineCharacterPresence> liveMap) {
    int totalBytes = estimateFriendsPacketBytes(friends, liveMap);
    if (totalBytes <= SAFE_FRAME_BUDGET) {
      return friends;
    }
    int baseWithoutMemos = L009FriendQueryCodec.FRIEND_INFOS_OUTER_BYTES;
    int maxMemoLen = 0;
    for (FriendRecord friend : friends) {
      Optional<OnlineCharacterPresence> live = Optional.ofNullable(liveMap.get(friend.characterId()));
      String memo = safe(friend.memo());
      maxMemoLen = Math.max(maxMemoLen, memo.length());
      baseWithoutMemos +=
          L009FriendQueryCodec.estimateFriendInfoArrayEntryBytes(friend, live)
              - L009FriendQuotaAndFrameGuard.estimateWstrBytes(memo);
    }
    if (baseWithoutMemos + friends.size() * 4 <= SAFE_FRAME_BUDGET) {
      int memoCap = findMaxUniformMemoCap(friends, baseWithoutMemos, maxMemoLen);
      List<FriendRecord> trimmed = applyMemoCap(friends, memoCap);
      log.warn(
          "[l009] 0x07F6 trimmed friend memos to fit budget: count={} origBytes={} cap={} finalBytes={}",
          friends.size(),
          totalBytes,
          memoCap,
          estimateFriendsPacketBytes(trimmed, liveMap));
      return trimmed;
    }
    return truncateFriendsTail(friends, liveMap, totalBytes);
  }

  static BoundedApplies fitApplies(
      List<FriendApplyRecord> sent, List<FriendApplyRecord> received) {
    int sentTotal = sumApplyBytes(sent);
    int receivedTotal = sumApplyBytes(received);
    int payloadBudget = SAFE_FRAME_BUDGET - L009FriendQueryCodec.FRIEND_APPLY_INFOS_OUTER_BYTES;
    if (sentTotal + receivedTotal <= payloadBudget) {
      return new BoundedApplies(sent, received);
    }
    int sentBudget = Math.min(sentTotal, Math.max(payloadBudget / 2, payloadBudget - receivedTotal));
    List<FriendApplyRecord> keptSent = takeAppliesWithinBudget(sent, sentBudget);
    int usedSent = sumApplyBytes(keptSent);
    List<FriendApplyRecord> keptReceived = takeAppliesWithinBudget(received, payloadBudget - usedSent);
    log.warn(
        "[l009] 0x54EF truncated friend apply lists: sent={}/{} received={}/{} origBytes={}",
        keptSent.size(),
        sent.size(),
        keptReceived.size(),
        received.size(),
        L009FriendQueryCodec.FRIEND_APPLY_INFOS_OUTER_BYTES + sentTotal + receivedTotal);
    return new BoundedApplies(keptSent, keptReceived);
  }

  static BoundedBlocking partitionBlocking(List<BlockingRecord> blocking) {
    int payloadBudget = SAFE_FRAME_BUDGET - L009FriendQueryCodec.BLOCKING_LIST_OUTER_BYTES;
    List<BlockingRecord> firstSlice = new ArrayList<>();
    List<BlockingRecord> overflow = new ArrayList<>();
    int usedBytes = 0;
    for (BlockingRecord rawItem : blocking) {
      BlockingRecord item = fitBlockingMemo(rawItem, payloadBudget);
      if (item == null) {
        continue;
      }
      int entryBytes = L009FriendQueryCodec.estimateBlockingArrayEntryBytes(item);
      if (overflow.isEmpty() && usedBytes + entryBytes <= payloadBudget) {
        firstSlice.add(item);
        usedBytes += entryBytes;
      } else {
        overflow.add(item);
      }
    }
    return new BoundedBlocking(List.copyOf(firstSlice), List.copyOf(overflow));
  }

  private static int findMaxUniformMemoCap(
      List<FriendRecord> friends, int baseWithoutMemos, int maxMemoLen) {
    int low = 0;
    int high = maxMemoLen;
    int best = 0;
    while (low <= high) {
      int mid = (low + high) >>> 1;
      int memoBytes = 0;
      for (FriendRecord friend : friends) {
        String capped = L009FriendQueryCodec.truncateUtf16Safely(friend.memo(), mid);
        memoBytes += L009FriendQuotaAndFrameGuard.estimateWstrBytes(capped);
      }
      if (baseWithoutMemos + memoBytes <= SAFE_FRAME_BUDGET) {
        best = mid;
        low = mid + 1;
      } else {
        high = mid - 1;
      }
    }
    return best;
  }

  private static List<FriendRecord> applyMemoCap(List<FriendRecord> friends, int memoCap) {
    List<FriendRecord> result = new ArrayList<>(friends.size());
    for (FriendRecord friend : friends) {
      String trimmed = L009FriendQueryCodec.truncateUtf16Safely(friend.memo(), memoCap);
      result.add(
          new FriendRecord(
              friend.characterId(),
              friend.accountId(),
              friend.characterName(),
              friend.className(),
              friend.level(),
              trimmed,
              friend.updatedAt()));
    }
    return List.copyOf(result);
  }

  private static List<FriendRecord> truncateFriendsTail(
      List<FriendRecord> friends, Map<Integer, OnlineCharacterPresence> liveMap, int origBytes) {
    int payloadBudget = SAFE_FRAME_BUDGET - L009FriendQueryCodec.FRIEND_INFOS_OUTER_BYTES;
    List<FriendRecord> kept = new ArrayList<>();
    int usedBytes = 0;
    for (FriendRecord friend : friends) {
      FriendRecord cleared =
          new FriendRecord(
              friend.characterId(),
              friend.accountId(),
              friend.characterName(),
              friend.className(),
              friend.level(),
              "",
              friend.updatedAt());
      Optional<OnlineCharacterPresence> live = Optional.ofNullable(liveMap.get(friend.characterId()));
      int entryBytes = L009FriendQueryCodec.estimateFriendInfoArrayEntryBytes(cleared, live);
      if (entryBytes > payloadBudget) {
        log.warn(
            "[l009] skipping oversized 0x07F6 friend entry charId={} bytes={}",
            friend.characterId(),
            entryBytes);
        continue;
      }
      if (usedBytes + entryBytes > payloadBudget) {
        break;
      }
      kept.add(cleared);
      usedBytes += entryBytes;
    }
    log.warn(
        "[l009] 0x07F6 truncated friend list tail: kept={}/{} origBytes={} finalBytes={}",
        kept.size(),
        friends.size(),
        origBytes,
        L009FriendQueryCodec.FRIEND_INFOS_OUTER_BYTES + usedBytes);
    return List.copyOf(kept);
  }

  private static List<FriendApplyRecord> takeAppliesWithinBudget(
      List<FriendApplyRecord> records, int budgetBytes) {
    List<FriendApplyRecord> kept = new ArrayList<>();
    int usedBytes = 0;
    for (FriendApplyRecord item : records) {
      int entryBytes = L009FriendQueryCodec.estimateFriendApplyArrayEntryBytes(item);
      if (entryBytes > budgetBytes) {
        log.warn(
            "[l009] skipping oversized 0x54EF apply entry oid={} bytes={}",
            item.oidApply(),
            entryBytes);
        continue;
      }
      if (usedBytes + entryBytes > budgetBytes) {
        break;
      }
      kept.add(item);
      usedBytes += entryBytes;
    }
    return List.copyOf(kept);
  }

  private static BlockingRecord fitBlockingMemo(BlockingRecord item, int payloadBudget) {
    int entryBytes = L009FriendQueryCodec.estimateBlockingArrayEntryBytes(item);
    if (entryBytes <= payloadBudget) {
      return item;
    }
    String originalMemo = safe(item.memo());
    int nonMemoBytes = entryBytes - L009FriendQuotaAndFrameGuard.estimateWstrBytes(originalMemo);
    int maxMemoWireBytes = payloadBudget - nonMemoBytes;
    if (maxMemoWireBytes < 4) {
      log.warn(
          "[l009] skipping oversized 0x5D87 blocking entry charId={} nonMemoBytes={} budget={}",
          item.characterId(),
          nonMemoBytes,
          payloadBudget);
      return null;
    }
    int maxMemoUnits = (maxMemoWireBytes - 4) / 2;
    String trimmedMemo = L009FriendQueryCodec.truncateUtf16Safely(originalMemo, maxMemoUnits);
    log.warn(
        "[l009] truncated oversized 0x5D87 blocking memo charId={} from {} to {} units",
        item.characterId(),
        originalMemo.length(),
        trimmedMemo.length());
    return new BlockingRecord(
        item.oidBlock(),
        item.characterId(),
        item.characterName(),
        item.className(),
        item.level(),
        trimmedMemo,
        item.updatedAt());
  }

  private static int estimateFriendsPacketBytes(
      List<FriendRecord> friends, Map<Integer, OnlineCharacterPresence> liveMap) {
    int total = L009FriendQueryCodec.FRIEND_INFOS_OUTER_BYTES;
    for (FriendRecord friend : friends) {
      Optional<OnlineCharacterPresence> live = Optional.ofNullable(liveMap.get(friend.characterId()));
      total += L009FriendQueryCodec.estimateFriendInfoArrayEntryBytes(friend, live);
    }
    return total;
  }

  private static int sumApplyBytes(List<FriendApplyRecord> records) {
    int total = 0;
    for (FriendApplyRecord item : records) {
      total += L009FriendQueryCodec.estimateFriendApplyArrayEntryBytes(item);
    }
    return total;
  }

  private static String safe(String value) {
    return value == null ? "" : value;
  }
}
