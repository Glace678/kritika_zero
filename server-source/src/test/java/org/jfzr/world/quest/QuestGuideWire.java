/*
 * 【模块职责】逐帧复核接取增量、状态、追踪栏及重开登录返回的条件；仅用于合成角色。
 * 【上游入口与下游输出】读取真实 GameContext 内存通道输出，按启用 XML 对照，比较 59898 与 2862 条件字节。
 * 【线程模型与不变量】同一线程释放每个 ByteBuf；不写原始报文、账号、角色名或物品正文。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增回包须明确验证字段和副作用，不能只数成功帧。
 */
package org.jfzr.world.quest;

import static org.jfzr.world.quest.QuestGuideData.check;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.QuestBusinessPackets;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.QuestStateNativeCodec;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;

final class QuestGuideWire {
  private final EmbeddedChannel channel;
  private final CharacterDao.Character role;
  private final Map<String, byte[]> conditions;

  QuestGuideWire(EmbeddedChannel channel, CharacterDao.Character role, Map<String, byte[]> conditions) {
    this.channel = channel;
    this.role = role;
    this.conditions = conditions;
  }

  private Map<Integer, byte[]> drain() {
    channel.runPendingTasks();
    var packets = new TreeMap<Integer, byte[]>();
    ByteBuf buffer;
    while ((buffer = channel.readOutbound()) != null) {
      try {
        check(buffer.readUnsignedShortLE() == buffer.readableBytes() + 2, "Frame size");
        check(buffer.readUnsignedShortLE() == 21984, "Wrong stream");
        int opcode = buffer.readUnsignedShortLE();
        byte[] body = new byte[buffer.readableBytes()];
        buffer.readBytes(body);
        check(packets.put(opcode, body) == null, "Duplicate frame " + opcode);
      } finally {
        buffer.release();
      }
    }
    return packets;
  }

  private byte[] single(int opcode) {
    var batch = drain();
    check(batch.keySet().equals(Set.of(opcode)), "Unexpected batch " + batch.keySet());
    return batch.get(opcode);
  }

  void rejectedIssuer() {
    var message = new PacketReader(single(3695));
    check(QuestCodec.readString(message).equals("请在任务发布者处接取（" + QuestGuideData.NPC_CONTROL + "）"),
        "Expected NPC requirement");
    check(message.remaining() == 0, "Trailing failure data");
  }

  void notice(List<String> expected, boolean changed) {
    if (changed) {
      check(QuestCodec.readNotice(single(15742)).equals(expected), "Notice replacement");
    } else {
      check(drain().isEmpty(), "Rejected notice produced a reply");
    }
  }

  void states(GameContext game, QuestGuideData.Goal added, List<String> notices, boolean first) {
    var batch = drain();
    var snapshot = game.quests().snapshot(role.id());
    var keys = new HashSet<>(List.of(4227, 5389, 15742, 54262));
    if (first) {
      keys.add(9317);
    }
    if (added != null) {
      keys.add(59898);
    }
    if (!snapshot.mainQuestId().isBlank()) {
      keys.add(38903);
    }
    check(keys.equals(batch.keySet()), "Unexpected frames " + batch.keySet() + " expected " + keys);
    if (first) {
      verifyZeroTier(batch.get(9317));
    }
    if (added != null) {
      check(conditions.put(added.active().questId(), changed(batch.get(59898), added)) == null,
          "Repeated change notification");
    }
    if (batch.containsKey(38903)) {
      var reader = new PacketReader(batch.get(38903));
      check(snapshot.mainQuestId().equals(QuestCodec.readString(reader)) && reader.remaining() == 0,
          "Wrong main pointer");
    }
    verifyStates(batch.get(4227));
    var marks = new PacketReader(batch.get(54262));
    check(QuestCodec.readString(marks).equals(role.name()), "Wrong scene marker owner");
    header(marks, "EnabledSectorIds", 14652);
    check(marks.u32() == 0 && marks.remaining() == 0, "Scene marker without a current stage");
    check(snapshot.notices().equals(notices), "Saved notice order");
    check(QuestCodec.readNotice(batch.get(15742)).equals(notices), "Returned notice order");
    var done = QuestStateNativeCodec.decode(5389, batch.get(5389));
    check(List.of().equals(done.values().get("CompletedQuests")), "Unexpected completed quest");
  }

  private void verifyZeroTier(byte[] body) {
    var reader = new PacketReader(body);
    check(role.name().equals(QuestCodec.readString(reader)) && reader.u32() == 27, "Unexpected stat change");
    check(QuestCodec.readString(reader).equals("0") && QuestCodec.readString(reader).equals("0"),
        "Nonzero tier");
    check(reader.u32() == 0 && reader.remaining() == 0, "Unexpected tier suffix");
  }

  private void verifyStates(byte[] body) {
    var states = (List<?>) QuestStateNativeCodec.decode(4227, body).values().get("QuestStates");
    var actual = new HashMap<Long, String>();
    for (Object entry : states) {
      var pair = (Map<?, ?>) entry;
      check(actual.put((Long) pair.get("Key"), (String) pair.get("Value")) == null, "Repeated state");
    }
    check(actual.size() == conditions.size(), "Wrong state count");
    for (String id : conditions.keySet()) {
      check("ACCEPTED".equals(actual.get(Integer.toUnsignedLong(ItemHash.of(id)))), "Wrong quest state");
    }
  }

  private byte[] changed(byte[] body, QuestGuideData.Goal expected) {
    var decoded = QuestStateNativeCodec.decode(59898, body);
    var values = decoded.values();
    check(role.name().equals(values.get("PlayerId")) && Long.valueOf(0).equals(values.get("IsDirectClear")),
        "Owner or clear flag mismatch");
    var changes = (List<?>) values.get("ChangedQuests");
    check(changes.size() == 1, "Wrong changed count");
    var value = ((Map<?, ?>) changes.getFirst()).get("Value");
    Map<String, Object> match = Map.of("QuestId", expected.active().questId(), "State", 3L,
        "ConditionType", 0L, "AcceptState", QuestBusinessPackets.condition(expected.active()),
        "Changes", List.of());
    check(match.equals(value), "Wrong acceptance condition");
    int start = field(decoded, "AcceptState.Id").offset();
    int end = field(decoded, "Changes.$fieldTag").offset();
    var last = field(decoded, "AcceptState.OidActiveCondition");
    check(start < end && last.offset() + last.bytes() == end, "Truncated condition");
    return Arrays.copyOfRange(body, start, end);
  }

  private static NativeWireCodec.Field field(NativeWireCodec.Decoded decoded, String name) {
    String path = "ChangedQuests[0].Value." + name;
    var matches = decoded.fields().stream().filter(f -> f.name().equals(path)).toList();
    check(matches.size() == 1, "Missing or repeated field " + path);
    return matches.getFirst();
  }

  byte[] login(GameContext game, Session session, List<String> notices) {
    var frames = new RoleBusinessFrames(game);
    var snapshot = frames.listSnapshot(session.account(), role, true);
    var packet = frames.byOpcode(snapshot, 2862);
    game.sendPacket(session, packet);
    byte[] body = single(2862);
    check(Arrays.equals(packet.body(), body), "Generated and emitted login quest frames differ");
    var reader = new PacketReader(body);
    check(session.account().equals(QuestCodec.readString(reader)), "Login owner mismatch");
    check(role.name().equals(QuestCodec.readString(reader)), "Login role mismatch");
    header(reader, "AcceptedQuests", 52878);
    check(reader.u32() == conditions.size(), "Login accepted count");
    var remaining = new HashMap<>(conditions);
    for (int index = 0; index < conditions.size(); index++) {
      byte[] bytes = remaining.remove(QuestCodec.readString(reader));
      check(bytes != null, "Missing or repeated active quest");
      header(reader, "item_second_" + index, OpcodeHash.hash16("Apple::ActiveCondition"));
      check(Arrays.equals(reader.bytes(bytes.length), bytes), "Login condition differs from acceptance");
    }
    check(remaining.isEmpty(), "Missing login quest");
    header(reader, "QuestsOnNoticeList", 14652);
    check(reader.u32() == notices.size(), "Login tracked count");
    for (String id : notices) {
      check(id.equals(QuestCodec.readString(reader)), "Login tracked quest order");
    }
    for (String field : List.of("CraftsOnNoticeList", "UpgradesOnNoticeList", "AcceptedPvpMissions")) {
      header(reader, field, 14652);
      check(reader.u32() == 0, "Unexpected additional tracking");
    }
    check(reader.remaining() == 0, "Trailing login fields");
    return body;
  }

  private static void header(PacketReader reader, String name, int type) {
    check(reader.u16() == OpcodeHash.hash16(name) && reader.u16() == type, "Header mismatch: " + name);
  }
}
