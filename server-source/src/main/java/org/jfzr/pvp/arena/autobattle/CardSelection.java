/* 【模块职责】从原始卡牌目录计算可用首轮点数、检查选牌与布阵，不以选牌完成触发胜负或通关。
 * 【上游入口与下游输出】0x034B、0x3208、0x92C8、0x2EC2 读写 p14_auto_card 与席位状态。
 * 【线程模型与不变量】每包使用当前 WAL 事务；每个卡牌标识只占一格，余额按已选卡重新计算。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整上限先核对 AutoBattleInfo.xml，运行 ZenithSocialRegression。
 */

package org.jfzr.pvp.arena.autobattle;

import static org.jfzr.social.community.SocialBody.require;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.jfzr.social.community.CommunityIdentity;
import org.jfzr.social.community.SocialBody;

final class CardSelection {
  record Placement(String cardId, int x, int y) {}

  private final RoomSql store;
  private final RoomSql.Room room;
  private final RoomSql.Seat player;
  private final RoomSql.Seat opponent;
  private final AutoBattleRules rules;

  CardSelection(RoomSql store, CommunityIdentity actor) throws SQLException {
    this.store = store;
    RoomSql.Room current = store.current(actor);
    this.player = current.member(actor);
    this.opponent = player.owner() ? current.guest() : current.seats().getFirst();
    require(!"WAITING".equals(player.state()) && !"WAITING".equals(opponent.state()), "not both ready");
    if (RoomSql.PHASE_LOBBY.equals(current.phase())) {
      require("READY".equals(player.state()) && "READY".equals(opponent.state()),
          "invalid phase transition");
      long deadline = System.currentTimeMillis() + RoomSql.cardSelectTimeoutMs();
      store.updatePhase(current.number(), RoomSql.PHASE_CARD_SELECT, deadline);
      current = store.current(actor);
    } else {
      require(RoomSql.PHASE_CARD_SELECT.equals(current.phase()), "card selection not allowed in phase");
      if (current.phaseDeadlineAt() <= 0L) {
        long deadline = System.currentTimeMillis() + RoomSql.cardSelectTimeoutMs();
        store.updatePhaseDeadline(current.number(), deadline);
        current = store.current(actor);
      }
    }
    this.room = current;
    this.rules = AutoBattleRules.configured();
    require(rules.stages().contains(room.stage()), "stage is no longer active");
  }

  void select(SocialBody body, Map<String, Object> reply) throws SQLException {
    String id = body.id();
    boolean add = body.bit();
    body.done();
    require("READY".equals(player.state()), "selection closed");
    AutoBattleRules.Card chosen = eligible(id);
    List<Placement> deck = deck(player);
    int spent = cost(deck);
    boolean selected = deck.stream().anyMatch(card -> card.cardId.equals(id));
    require(add != selected, "card selection unchanged");
    if (add) {
      require(deck.size() < rules.maxCards(), "deck full");
      require(chosen.cost() <= rules.budget() - spent, "insufficient selection budget");
      add(id, deck);
      spent += chosen.cost();
    } else {
      String delete = "DELETE FROM p14_auto_card WHERE character_id=? AND card_id=?";
      store.change(delete, player.character(), id);
      spent -= chosen.cost();
    }
    store.project(player.character(), room.stage(), "CARD_SELECT");
    reply.put("BattleCost", rules.budget() - spent);
    reply.put("Result", true);
  }

  private void add(String id, List<Placement> deck) throws SQLException {
    // 从左下角开始放入第一处空位。已选数量为 n 时检查前 n+1 格就足够。
    for (int index = 0; index <= deck.size(); index++) {
      int x = index % rules.width();
      int y = index / rules.width();
      if (deck.stream().noneMatch(card -> card.x == x && card.y == y)) {
        String sql = "INSERT INTO p14_auto_card(character_id,card_id,pos_x,pos_y) VALUES(?,?,?,?)";
        store.change(sql, player.character(), id, x, y);
        return;
      }
    }
    throw new IllegalStateException("board and deck disagree");
  }

  private AutoBattleRules.Card eligible(String id) {
    AutoBattleRules.Card card = rules.cards().get(id);
    int maxCost = rules.maxCardCostForRound(room.roundNo());
    require(card != null && card.cost() <= maxCost, "card unavailable this round");
    return card;
  }

  private int cost(List<Placement> deck) {
    require(deck.size() <= rules.maxCards(), "invalid deck size");
    int total = 0;
    for (Placement placement : deck) {
      require(inBounds(placement.x, placement.y), "invalid card position");
      int amount = eligible(placement.cardId).cost();
      require(amount <= rules.budget() - total, "invalid deck cost");
      total += amount;
    }
    return total;
  }

  private List<Placement> deck(RoomSql.Seat seat) throws SQLException {
    String query = """
        SELECT card_id,pos_x,pos_y FROM p14_auto_card WHERE character_id=? ORDER BY pos_x,pos_y
        """;
    return store.read(query, rows -> new Placement(rows.getString(1), rows.getInt(2), rows.getInt(3)),
        seat.character());
  }

  void finish(SocialBody body, Map<String, Object> reply) throws SQLException {
    body.done();
    require("READY".equals(player.state()), "already locked");
    List<Placement> mine = deck(player);
    require(cost(mine) > 0, "empty deck");
    boolean otherLocked = !"READY".equals(opponent.state());
    List<Placement> enemy = otherLocked ? deck(opponent) : List.of();
    require(!otherLocked || cost(enemy) > 0, "missing rival deck");
    store.state(player.character(), "LOCKED");
    store.project(player.character(), room.stage(), "LOCKED");
    long now = System.currentTimeMillis();
    if (otherLocked) {
      store.updatePhaseDeadline(room.number(), now + RoomSql.positionTimeoutMs());
    } else if (room.phaseDeadlineAt() <= 0L
        || room.phaseDeadlineAt() < now + RoomSql.positionTimeoutMs()) {
      store.updatePhaseDeadline(room.number(), now + RoomSql.cardSelectTimeoutMs());
    }
    reply.put("MyNewCardsPositions", RoomWire.positions(mine));
    reply.put("EnemyNewCardsPositions", RoomWire.positions(List.of()));
    reply.put("IsRoomOwner", player.owner());
    reply.put("IsCanBattle", otherLocked && !enemy.isEmpty());
  }

  void move(SocialBody body) throws SQLException {
    int x = body.number();
    int y = body.number();
    String id = body.id();
    body.done();
    require(inBounds(x, y) && "LOCKED".equals(player.state()), "position unavailable");
    String query = """
        UPDATE p14_auto_card SET pos_x=?,pos_y=?
        WHERE character_id=? AND card_id=? AND NOT EXISTS(
          SELECT 1 FROM p14_auto_card WHERE character_id=? AND pos_x=? AND pos_y=?)
        """;
    store.change(query, x, y, player.character(), id, player.character(), x, y);
  }

  void positioned(SocialBody body) throws SQLException {
    body.done();
    require("LOCKED".equals(player.state()) && cost(deck(player)) > 0, "invalid positioning state");
    store.state(player.character(), "POSITIONED");
    store.project(player.character(), room.stage(), "POSITIONED");
  }

  private boolean inBounds(int x, int y) {
    return x >= 0 && x < rules.width() && y >= 0 && y < rules.height();
  }
}
