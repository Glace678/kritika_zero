/*
 * 【模块职责】读取日常接取、完成列表并编码任务状态与积分。
 * 【上游入口与下游输出】DailyMissionSync 使用 0xFF4C、0xD3DA 的原生有界列表，状态可发 0x8F32。
 * 【线程模型与不变量】解析校验尾及列表大小；不在这里接任务、改进度或派发积分。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改容器标签后跑 Phase8PlayabilityRegression 与 p4_feature_completion_e2e.py 日常链。
 */
package org.jfzr.protocol;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.jfzr.feature.DailyMissionService;

/** Native DailyTodo flat vector contracts from the pinned x86 client. */
public final class DailyMissionWire {
  private DailyMissionWire() {}

  public record Command(int missionType, List<String> ids) {}

  public static Command read(Packet packet) {
    boolean accepting = packet.opcode() == 0xff4c;
    if (!accepting && packet.opcode() != 0xd3da) {
      throw new IllegalArgumentException("Unknown daily action");
    }

    var body = NativeRequestEnvelope.payload(packet, accepting ? 8 : 12, 48 * 1024);
    var packetReader = new PacketReader(body);
    int type = accepting ? 1 : (int) packetReader.u32();
    String field = accepting ? "AcceptDailyTodoList" : "CompleteIds";
    if (packetReader.u16() != NativeWireCodec.hash(field) || packetReader.u16() != 14652) {
      throw new IllegalArgumentException("Wrong daily vector");
    }

    long size = packetReader.u32();
    if (size > 128 || size * 4 > packetReader.remaining()) {
      throw new IllegalArgumentException("Invalid daily vector size");
    }

    var ids = new LinkedHashSet<String>();
    for (int i = 0; i < size; i++) {
      String id = QuestCodec.readString(packetReader);
      if (!id.matches("[A-Za-z0-9_.:-]{1,160}")) {
        throw new IllegalArgumentException("Invalid daily identifier");
      }

      ids.add(id);
    }
    if (packetReader.remaining() != 0) {
      throw new IllegalArgumentException("Unconsumed daily request data");
    }

    return new Command(type, List.copyOf(ids));
  }

  public static Packet accepted(List<DailyMissionService.State> states) {
    var conditions =
        states.stream()
            .map(
                state -> {
                  var stages =
                      state.remaining().entrySet().stream()
                          .filter(entry -> !entry.getKey().equals("*"))
                          .map(
                              inputEntry ->
                                  new org.jfzr.data.dao.QuestDao.StageObjective(
                                      inputEntry.getKey(), inputEntry.getValue(), 0))
                          .toList();
                  var active =
                      new org.jfzr.data.dao.QuestDao.Active(
                          state.id(),
                          state.completable() ? "COMPLETABLE" : "ACCEPTED",
                          List.of(),
                          stages);
                  var condition = QuestBusinessPackets.condition(active);
                  return Map.<String, Object>of("Value", condition);
                })
            .toList();
    var writer = new NativeWireCodec.Wire(null, Map.of("AcceptedConditions", conditions));
    writer.objects(
        "AcceptedConditions", "Apple::ActiveCondition", QuestStateNativeCodec::activeCondition);
    writer.finish();
    return new Packet(0x8f32, writer.out.toByteArray());
  }

  public static Packet complete(List<String> ids, Instant time) {
    var out = new PacketWriter().fieldTag("CompleteIds").u16(14652).u32(ids.size());
    for (String id : ids) {
      out.bytes(RoleListBuilder.wstr(id));
    }

    return new Packet(
        0x5584,
        out.fieldTag("CompletedTime")
            .u16(30425)
            .u64(RoleProtocolDefaults.micros(LocalDateTime.ofInstant(time, ZoneOffset.UTC)))
            .toByteArray());
  }

  public static Packet points(Map<String, Integer> points) {
    return new Packet(
        0x0069,
        new PacketWriter()
            .fieldTag("Achievement")
            .u16(30598)
            .u32(points.get("DayPoint"))
            .u32(points.get("WeekPoint"))
            .u32(0)
            .u32(0)
            .u8(0)
            .toByteArray());
  }
}
