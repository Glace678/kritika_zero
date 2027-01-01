// 【模块职责】在角色改名事务提交后刷新在线会话元数据，并向同城镇玩家、在线好友与在线公会成员广播新角色名。
// 【上游入口与下游输出】由 P12StockSyncSender.PostCommitSync.flush 调用；复用 RoleBusinessFrames、FriendPushBridge 与 GuildSync。
// 【线程模型与不变量】仅在写事务提交后执行只读查询与隔离推送；任何广播异常仅记录告警，绝不中断主回复或回滚已提交改名。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更广播包或筛选边界后运行 TownRenameAndEquipGivenNameRegression 与 SocialRuntimeBridgeRegression。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.game.GameContext;
import org.jfzr.game.GuildSync;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.social.community.FriendPushBridge;
import org.jfzr.social.community.FriendQueries;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class P12CharacterRenameBroadcast {
  private static final Logger log = LoggerFactory.getLogger(P12CharacterRenameBroadcast.class);
  private static final int OP_PLAYER_STATIC_INFO = 15240;
  private static final int OP_PLAYER_DYNAMIC_INFO = 15724;
  private static final String FRIEND_CHANGE_RENAME = "Rename";

  private P12CharacterRenameBroadcast() {}

  static void broadcastAfterCommit(
      GameContext context,
      Session clientSession,
      P12StockSaveBridge.CharacterRenameSync rename) {
    if (context == null
        || clientSession == null
        || rename == null
        || rename.characterId() <= 0
        || rename.newName() == null
        || rename.newName().isBlank()) {
      return;
    }
    boolean hasGuildTables = hasTables(context.database(), "game_guild", "guild_member");
    RoleBusinessFrames.Snapshot snapshot = refreshSelfSession(context, clientSession, rename, hasGuildTables);
    broadcastTownPeers(context, clientSession, rename, snapshot, hasGuildTables);
    broadcastOnlineFriends(context, rename);
    broadcastOnlineGuild(context, rename, hasGuildTables);
  }

  private static RoleBusinessFrames.Snapshot refreshSelfSession(
      GameContext context,
      Session clientSession,
      P12StockSaveBridge.CharacterRenameSync rename,
      boolean hasGuildTables) {
    try {
      clientSession.equipmentPublishedRevision(null);
      clientSession.actorStatusPublishedRevision(null);
      CharacterDao.Character character = context.characters().findById((long) rename.characterId());
      RoleBusinessFrames.Snapshot snapshot = null;
      if (character != null && clientSession.account() != null && !clientSession.account().isBlank()) {
        RoleBusinessFrames frames = new RoleBusinessFrames(context);
        snapshot = frames.snapshot(clientSession.account(), character, clientSession.villageEntry());
        context.sendPacket(clientSession, frames.byOpcode(snapshot, OP_PLAYER_STATIC_INFO));
        context.sendPacket(clientSession, frames.byOpcode(snapshot, OP_PLAYER_DYNAMIC_INFO));
      }
      if (hasGuildTables) {
        GuildSync.floating(context, clientSession, List.of(rename.newName()));
      }
      return snapshot;
    } catch (RuntimeException ex) {
      log.warn("[rename-sync] self metadata refresh skipped char={}: {}",
          rename.characterId(), ex.getMessage());
      return null;
    }
  }

  private static void broadcastTownPeers(
      GameContext context,
      Session clientSession,
      P12StockSaveBridge.CharacterRenameSync rename,
      RoleBusinessFrames.Snapshot snapshot,
      boolean hasGuildTables) {
    if (!clientSession.villageEntry() || context.sessions() == null) {
      return;
    }
    Packet otherPlayerPacket = buildOtherPlayerPacket(context, clientSession, snapshot);
    if (otherPlayerPacket == null && !hasGuildTables) {
      return;
    }
    for (Session peer : context.sessions().byStage(Stage.GAME)) {
      if (peer == clientSession || !isLiveTownPeer(clientSession, peer)) {
        continue;
      }
      deliverTownRefresh(context, peer, rename.newName(), otherPlayerPacket, hasGuildTables);
    }
  }

  private static Packet buildOtherPlayerPacket(
      GameContext context, Session clientSession, RoleBusinessFrames.Snapshot snapshot) {
    RoleBusinessFrames.Scene scene = clientSession.sceneIdentity();
    float[] pos = clientSession.scenePosition();
    float[] dir = clientSession.sceneDirection();
    if (snapshot == null
        || scene == null
        || pos == null
        || dir == null
        || pos.length < 3
        || dir.length < 3
        || scene.actorSerial() != clientSession.playerSerial()) {
      return null;
    }
    try {
      RoleBusinessFrames.Scene currentScene =
          new RoleBusinessFrames.Scene(
              scene.actorSerial(), scene.objectType(), scene.collisionGroup(), scene.team(),
              pos[0], pos[1], pos[2], dir[0], dir[1], dir[2],
              scene.sx(), scene.sy(), scene.sz(),
              scene.randomSeed(), scene.stageMaster(), scene.village());
      return new RoleBusinessFrames(context).otherPlayer(snapshot, currentScene);
    } catch (RuntimeException ex) {
      log.warn("[rename-sync] otherPlayer frame build skipped char={}: {}",
          clientSession.characterId(), ex.getMessage());
      return null;
    }
  }

  private static void deliverTownRefresh(
      GameContext context,
      Session peer,
      String newName,
      Packet otherPlayerPacket,
      boolean hasGuildTables) {
    try {
      if (otherPlayerPacket != null) {
        context.sendPacket(peer, otherPlayerPacket);
      }
      if (hasGuildTables) {
        GuildSync.floating(context, peer, List.of(newName));
      }
    } catch (RuntimeException ex) {
      log.warn("[rename-sync] town broadcast skipped peer={}: {}", peer.id(), ex.getMessage());
    }
  }

  private static boolean isLiveTownPeer(Session sender, Session peer) {
    return peer != null
        && peer.channel() != null
        && peer.channel().isActive()
        && !peer.isRevoked()
        && peer.characterId() > 0
        && Phase8GameplayRouter.shouldReceiveVehicleBroadcast(sender, peer);
  }

  private static void broadcastOnlineFriends(
      GameContext context, P12StockSaveBridge.CharacterRenameSync rename) {
    List<FriendQueries.FriendRecord> friends = loadMutualFriends(context.database(), rename.characterId());
    if (friends.isEmpty()) {
      return;
    }
    boolean useBridge = P12SocialService.hasSocialPacketPusher();
    for (FriendQueries.FriendRecord friend : friends) {
      pushFriendRename(context, friend.characterId(), rename.oldName(), rename.newName(), useBridge);
    }
  }

  private static void pushFriendRename(
      GameContext context, int friendCharId, String oldName, String newName, boolean useBridge) {
    try {
      if (useBridge) {
        FriendPushBridge.pushChangeFriendInfo(
            friendCharId, oldName, FRIEND_CHANGE_RENAME, newName, true, 0L);
        return;
      }
      Session peer = findLiveSessionByCharacter(context, friendCharId);
      if (peer == null) {
        return;
      }
      Map<String, Object> fields = new LinkedHashMap<>();
      fields.put("FriendName", oldName == null ? "" : oldName);
      fields.put("ChangeType", FRIEND_CHANGE_RENAME);
      fields.put("Value1", newName);
      fields.put("Value2", true);
      fields.put("Value3", 0L);
      context.sendPacket(
          peer, P12BinaryWireCodec.encodeS2c(FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO, fields));
    } catch (RuntimeException ex) {
      log.warn("[rename-sync] friend broadcast skipped targetChar={}: {}",
          friendCharId, ex.getMessage());
    }
  }

  private static void broadcastOnlineGuild(
      GameContext context, P12StockSaveBridge.CharacterRenameSync rename, boolean hasGuildTables) {
    if (!hasGuildTables) {
      return;
    }
    try {
      GuildDao.Guild guild = new GuildDao(context.database()).current((long) rename.characterId());
      if (guild != null) {
        GuildSync.refreshGuild(context, guild.oid());
      }
    } catch (RuntimeException ex) {
      log.warn("[rename-sync] guild broadcast skipped char={}: {}",
          rename.characterId(), ex.getMessage());
    }
  }

  private static List<FriendQueries.FriendRecord> loadMutualFriends(
      Database database, int characterId) {
    if (database == null) {
      return List.of();
    }
    try (Connection conn = database.open()) {
      if (!TradeModels.tableExists(conn, "p12_friend_relation")
          || !TradeModels.tableExists(conn, "game_character")) {
        return List.of();
      }
      return FriendQueries.listFriends(conn, characterId);
    } catch (SQLException | RuntimeException ex) {
      log.warn("[rename-sync] friend lookup skipped char={}: {}", characterId, ex.getMessage());
      return List.of();
    }
  }

  private static Session findLiveSessionByCharacter(GameContext context, int characterId) {
    if (context.sessions() == null || characterId <= 0) {
      return null;
    }
    for (Session session : context.sessions().byStage(Stage.GAME)) {
      if (session.characterId() == characterId
          && !session.isRevoked()
          && session.channel() != null
          && session.channel().isActive()) {
        return session;
      }
    }
    return null;
  }

  private static boolean hasTables(Database database, String... tables) {
    if (database == null) {
      return false;
    }
    try (Connection conn = database.open()) {
      for (String table : tables) {
        if (!TradeModels.tableExists(conn, table)) {
          return false;
        }
      }
      return true;
    } catch (SQLException | RuntimeException ex) {
      return false;
    }
  }
}
