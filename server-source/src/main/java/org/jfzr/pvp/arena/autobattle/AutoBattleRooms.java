/*
 * 【模块职责】以真实角色和原始卡表管理零消耗公开对战房间；房间请求不能直接结算战果。
 * 【上游入口与下游输出】P12ProgressionMiscService 的 0xCE20、0xEB2A 等调用，结果投影到 p12_autobattle_session。
 * 【线程模型与不变量】完整请求在单次 runAtomic 内验证；身份、双方席位、首轮选牌与余额必须同时有效。
 * 【安全修改指南（供人类与轻量 AI 阅读）】对战状态变化先查 RoomSql 和 CardSelection，运行 ZenithSocialRegression。
 */
package org.jfzr.pvp.arena.autobattle;

import static org.jfzr.feature.P12ProgressionMiscService.*;
import static org.jfzr.social.community.SocialBody.require;

import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.social.community.CommunityIdentity;
import org.jfzr.social.community.SocialBody;

public final class AutoBattleRooms {
  private static final int KICK = 0x6162;
  private static final int CHANGE_POSITION = 0x92C8;
  private static final int POSITIONED = 0x2EC2;

  private record Commit(Map<String, Object> fields, Map<Integer, String> changes) {}

  private final RoomSql store;
  private final CommunityIdentity actor;
  private final Map<String, Object> fields = new HashMap<>();

  private AutoBattleRooms(RoomSql store, CommunityIdentity actor) {
    this.store = store;
    this.actor = actor;
  }

  public static Map<Integer, String> apply(
      P12WaveStateDao dao, int character, Session session, Packet packet, Map<String, Object> reply) {
    try {
      require(character > 0 && session.characterId() == character, "unselected character");
      Commit committed = dao.runAtomic(true, connection -> {
        CommunityIdentity actor = CommunityIdentity.owner(connection, session);
        require(actor.characterId() == character, "character changed");
        AutoBattleRooms handler = new AutoBattleRooms(new RoomSql(connection), actor);
        handler.dispatch(packet.opcode(), new SocialBody(packet));
        return new Commit(Map.copyOf(handler.fields), handler.store.changes());
      });
      reply.putAll(committed.fields());
      return committed.changes();
    } catch (BusinessRejectionException rejected) {
      SocialBody.reject(packet, reply);
      return Map.of();
    }
  }

  private void dispatch(int opcode, SocialBody body) throws SQLException {
    switch (opcode) {
      case OP_AUTOBATTLE_CREATE -> create(body);
      case OP_AUTOBATTLE_JOIN -> join(body);
      case OP_AUTOBATTLE_LEAVE -> leave(body, false);
      case KICK -> leave(body, true);
      case OP_AUTOBATTLE_READY -> ready(body);
      case OP_AUTOBATTLE_ROOM_LIST -> RoomWire.list(store, body, fields);
      case OP_AUTOBATTLE_SELECT_CARD -> new CardSelection(store, actor).select(body, fields);
      case OP_AUTOBATTLE_FINISH -> new CardSelection(store, actor).finish(body, fields);
      case CHANGE_POSITION -> new CardSelection(store, actor).move(body);
      case POSITIONED -> new CardSelection(store, actor).positioned(body);
      case OP_AUTOBATTLE_END -> {
        body.done();
        // 0xDDCD 为空的客户端通知。没有权威裁决时，绝不能凭通知写胜者、累计胜场或发物资。
        throw new BusinessRejectionException("no authoritative battle outcome");
      }
      default -> throw new BusinessRejectionException("no server transition for this notification");
    }
  }

  private void create(SocialBody body) throws SQLException {
    String title = body.id();
    int cost = body.number();
    require(cost == 0, "room requires a separate settlement");
    require(body.u16() == 1 && body.u16() == 0, "only public rooms are supported");
    String stageId = body.id();
    body.done();
    String stage = AutoBattleRules.configured().stage(stageId);
    store.requireFree(actor.characterId());
    String sql = """
        INSERT INTO p14_auto_room(title,stage_id,owner_id,cost) VALUES(?,?,?,?)
        ON CONFLICT(owner_id) DO NOTHING RETURNING id
        """;
    int number = store.scalar(sql, title, stage, actor.characterId(), cost);
    store.enter(actor, number, true);
    store.project(actor.characterId(), stage, "ROOM_OPEN");
    fields.put("RoomNumber", number);
  }

  private void join(SocialBody body) throws SQLException {
    int number = body.positive();
    require(body.u16() == 1 && body.u16() == 0, "only public rooms are supported");
    body.done();
    store.requireFree(actor.characterId());
    RoomSql.Room room = store.room(number);
    require(room.seats().size() == 1, "room full");
    RoomSql.Seat owner = room.seats().getFirst();
    require(owner.account() != actor.accountId() && owner.level() > 0, "invalid opponent");
    require(AutoBattleRules.configured().stages().contains(room.stage()), "unknown stage");
    store.enter(actor, number, false);
    store.project(actor.characterId(), room.stage(), "JOINED");
    fields.put("OwnerPlayerId", owner.name());
    fields.put("OwnerLevel", owner.level());
  }

  private void ready(SocialBody body) throws SQLException {
    boolean value = body.bit();
    body.done();
    RoomSql.Room room = store.current(actor);
    RoomSql.Seat member = room.member(actor);
    require(room.seats().size() == 2, "missing opponent");
    if (value) {
      require("WAITING".equals(member.state()), "state already changed");
      store.state(member.character(), "READY");
      store.project(member.character(), room.stage(), "READY");
      return;
    }
    require("READY".equals(member.state()), "cannot unready now");
    for (RoomSql.Seat seat : room.seats()) {
      reset(room, seat);
    }
  }

  private void leave(SocialBody body, boolean kick) throws SQLException {
    String requested = kick ? body.id() : null;
    body.done();
    RoomSql.Room room = store.current(actor);
    RoomSql.Seat member = room.member(actor);
    if (kick) {
      require(member.owner() && room.guest().name().equals(requested), "not the room owner or wrong target");
    }
    if (member.owner() && !kick) {
      for (RoomSql.Seat seat : room.seats()) {
        store.project(seat.character(), room.stage(), "LEFT");
      }
      store.change("DELETE FROM p14_auto_room WHERE id=? AND owner_id=?", room.number(), actor.characterId());
      return;
    }
    int guest = room.guest().character();
    store.change("DELETE FROM p14_auto_seat WHERE character_id=? AND room_id=?", guest, room.number());
    store.project(guest, room.stage(), "LEFT");
    reset(room, room.seats().getFirst());
  }

  private void reset(RoomSql.Room room, RoomSql.Seat seat) throws SQLException {
    store.update("DELETE FROM p14_auto_card WHERE character_id=?", seat.character());
    store.state(seat.character(), "WAITING");
    store.project(seat.character(), room.stage(), seat.owner() ? "ROOM_OPEN" : "JOINED");
  }
}
