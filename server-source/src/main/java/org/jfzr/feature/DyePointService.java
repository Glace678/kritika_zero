// 【模块职责】接收染色及购买染色点请求，协调颜色和钱包回执。
// 【上游入口与下游输出】游戏路由调用，通过 AvatarDyes 与相应点数操作更新背包。
// 【线程模型与不变量】会话角色与购买规则确定范围，包中颜色不直接写任意实例。
// 【安全修改指南（供人类与轻量 AI 阅读）】复核原渠道字段、当前点数和重复应用。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.DyePointCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class DyePointService {
  private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(DyePointService.class);
  private static final int MAX_DYE_TARGETS = 30;

  private DyePointService() {}

  public record DyeReceipt(
      int beforePoints, int afterPoints, int cost, Map<Long, Map<Integer, Integer>> palettes) {
    public DyeReceipt {
      var copy = new LinkedHashMap<Long, Map<Integer, Integer>>();
      for (var entry : palettes.entrySet()) {
        copy.put(entry.getKey(), Map.copyOf(entry.getValue()));
      }
      palettes = Map.copyOf(copy);
    }
  }

  public static int balance(Database db, long accountId) {
    if (db == null || accountId <= 0) {
      throw new IllegalArgumentException("Invalid dye balance account");
    }
    return new SessionValuesDao(db).dyePoints(accountId);
  }

  public static int balanceForCharacter(Database db, long characterId) {
    if (db == null || characterId <= 0) {
      throw new IllegalArgumentException("Invalid dye balance character");
    }
    String query =
        "SELECT coalesce(a.points,0) FROM game_character ch LEFT JOIN account_dye_point a ON"
            + " a.account_id=ch.account_id WHERE ch.id=? AND ch.delete_at IS NULL";
    try (var connection = db.open();
        var statement = connection.prepareStatement(query)) {
      statement.setLong(1, characterId);
      try (var rows = statement.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown character");
        }
        return rows.getInt(1);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read character dye balance failed", failure);
    }
  }

  public static int balance(GameContext ctx, Session clientSession) {
    if (ctx == null || clientSession == null) {
      throw new IllegalArgumentException("Missing dye balance context");
    }
    long accountId = ctx.features().resolveAccountId(clientSession);
    return balance(ctx.database(), accountId);
  }

  public static DyeReceipt applyChanges(
      Database db, long characterId, List<AvatarDyes.Change> changes) {
    if (db == null || characterId <= 0) {
      throw new IllegalArgumentException("Invalid dye target character");
    }
    validateChanges(changes, SoloGuildProgress.catalog(db));
    verifyActiveCharacterAndTargets(db, characterId, changes);
    AvatarDyes.Wallet wallet = AvatarDyes.dye(db, characterId, changes);
    var affectedInstances = resolveAffectedInstances(db, characterId, changes);
    var persisted = AvatarDyes.palettes(db, affectedInstances);
    int cost = Math.subtractExact(wallet.oldPoints(), wallet.newPoints());
    return new DyeReceipt(wallet.oldPoints(), wallet.newPoints(), cost, persisted);
  }

  private static void validateChanges(List<AvatarDyes.Change> changes, AppearanceCatalog catalog) {
    if (catalog == null || changes == null || changes.isEmpty() || changes.size() > MAX_DYE_TARGETS) {
      throw new IllegalArgumentException("Dye catalog/request unavailable");
    }
    var seenTargets = new HashSet<String>();
    for (var change : changes) {
      if (change == null
          || (change.tab() != 1 && change.tab() != 2)
          || !AppearanceCatalog.isValidWearSlot(change.tab(), change.slot())
          || !seenTargets.add(change.tab() + ":" + change.slot())) {
        throw new IllegalArgumentException("Invalid or duplicate dye target");
      }
      validateChannelMap(change.channels(), catalog);
    }
  }

  private static void validateChannelMap(
      Map<Integer, Integer> channels, AppearanceCatalog catalog) {
    if (channels == null
        || channels.isEmpty()
        || channels.size() > AppearanceCatalog.MAX_DYE_CHANNELS) {
      throw new IllegalArgumentException("Invalid dye channels");
    }
    for (var entry : channels.entrySet()) {
      Integer channel = entry.getKey();
      Integer color = entry.getValue();
      if (channel == null
          || color == null
          || !AppearanceCatalog.isValidChannel(channel)
          || !catalog.hasColor(color)) {
        throw new IllegalArgumentException("Unknown dye channel or color");
      }
    }
  }

  private static void verifyActiveCharacterAndTargets(
      Database db, long characterId, List<AvatarDyes.Change> changes) {
    try (var connection = db.open()) {
      ensureActiveCharacter(connection, characterId);
      if (hasInventoryExpireTimeColumn(connection)) {
        ensureTargetsNotExpired(connection, characterId, changes);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Verify dye target failed", failure);
    }
  }

  private static void ensureActiveCharacter(Connection connection, long characterId)
      throws SQLException {
    String query = "SELECT 1 FROM game_character WHERE id=? AND delete_at IS NULL";
    try (var statement = connection.prepareStatement(query)) {
      statement.setLong(1, characterId);
      try (var rows = statement.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown or deleted character");
        }
      }
    }
  }

  private static boolean hasInventoryExpireTimeColumn(Connection connection) throws SQLException {
    try (var statement = connection.prepareStatement("PRAGMA table_info(character_inventory)");
        var rows = statement.executeQuery()) {
      while (rows.next()) {
        if ("expire_time".equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static void ensureTargetsNotExpired(
      Connection connection, long characterId, List<AvatarDyes.Change> changes)
      throws SQLException {
    String query =
        "SELECT 1 FROM p3_worn w"
            + " JOIN character_inventory v"
            + " ON v.id=w.instance AND v.character_id=w.character_id AND v.equipped=1"
            + " WHERE w.character_id=? AND w.tab=? AND w.slot=?"
            + " AND (trim(coalesce(v.expire_time,''), ' ' || char(9) || char(10) || char(13))=''"
            + " OR julianday(v.expire_time) > julianday('now'))";
    try (var statement = connection.prepareStatement(query)) {
      for (var change : changes) {
        if (!hasActiveDyeTarget(statement, characterId, change)) {
          throw new IllegalArgumentException("Expired or unavailable dye target");
        }
      }
    }
  }

  private static boolean hasActiveDyeTarget(
      PreparedStatement statement, long characterId, AvatarDyes.Change change)
      throws SQLException {
    statement.setLong(1, characterId);
    statement.setInt(2, change.tab());
    statement.setInt(3, change.slot());
    try (var rows = statement.executeQuery()) {
      return rows.next();
    }
  }

  private static List<Long> resolveAffectedInstances(
      Database db, long characterId, List<AvatarDyes.Change> changes) {
    var targets = new HashSet<String>();
    for (var change : changes) {
      targets.add(change.tab() + ":" + change.slot());
    }
    return Phase3Gear.worn(db, characterId).stream()
        .filter(worn -> targets.contains(worn.tab() + ":" + worn.slot()))
        .map(Phase3Gear.Worn::instance)
        .toList();
  }

  public static void apply(GameContext ctx, Session clientSession, Packet packet) {
    AvatarDyes.Wallet wallet;
    try {
      if (!WearSync.selected(ctx, clientSession)) {
        throw new IllegalArgumentException("No selected role");
      }

      var changes = org.jfzr.protocol.PlayerEquipInfoBuilder.dyes(packet.body());
      validateChanges(changes, SoloGuildProgress.catalog(ctx.database()));
      verifyActiveCharacterAndTargets(ctx.database(), clientSession.characterId(), changes);
      wallet = AvatarDyes.dye(ctx.database(), clientSession.characterId(), changes);
    } catch (IllegalArgumentException rejected) {
      reply(ctx, clientSession, 1);
      return;
    } catch (IllegalStateException failure) {
      LOG.error("Could not commit dye change for role {}", clientSession.characterId(), failure);
      reply(ctx, clientSession, 1);
      return;
    }
    try {
      if (wallet.newPoints() != wallet.oldPoints()) {
        ctx.sendRaw(
            clientSession,
            DyePointCodec.changed(clientSession.account(), wallet.newPoints(), wallet.oldPoints()));
      }

      WearSync.publish(ctx, clientSession);
    } catch (RuntimeException unavailable) {
      LOG.warn("Dye committed; selection will restore the saved appearance", unavailable);
    }
    reply(ctx, clientSession, 0);
  }

  private static void reply(GameContext context, Session session, int result) {
    context.sendRaw(session, new Packet(0xE237, new org.jfzr.protocol.PacketWriter().u32(result).toByteArray()));
  }

  public static void purchase(GameContext gameContext, Session clientSession, Packet packet) {
    SessionValuesDao.DyePurchase dyePurchase;
    long accountId;
    try {
      long product = DyePointCodec.product(packet.body());
      accountId = gameContext.features().resolveAccountId(clientSession);
      dyePurchase =
          new SessionValuesDao(gameContext.database())
              .buyDye(accountId, (long) clientSession.characterId(), product);
    } catch (IllegalArgumentException rejected) {
      gameContext.sendRaw(clientSession, DyePointCodec.result(false));
      return;
    } catch (IllegalStateException failure) {
      LOG.error("Could not purchase dye points for account {}", clientSession.account(), failure);
      gameContext.sendRaw(clientSession, DyePointCodec.result(false));
      return;
    }
    if (dyePurchase.success()) {
      gameContext.sendRaw(
          clientSession,
          DyePointCodec.changed(
              clientSession.account(), dyePurchase.after(), dyePurchase.before()));
      gameContext.sendRaw(
          clientSession,
          new Packet(
              61256,
              FeaturePackets.cashInfo(
                  dyePurchase.cash(), gameContext.features().db().boundCashPoint(accountId))));
    }

    gameContext.sendRaw(clientSession, DyePointCodec.result(dyePurchase.success()));
  }
}
