// 【模块职责】验证同村关系只向收到创建帧的席位单向生效，以及 60/20/5 Hz 末样本合流。
// 【上游入口与下游输出】使用内嵌事件循环、真实位置编码和独立回读；没有外网、账号或真实角色。
// 【线程模型与不变量】控制时钟与队列共同推进，篡改身份、换区或清理后不得寄送已过期的定时事件。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留最远休眠席、未订阅席和换角对照。不得解释为全客户端登录。
package org.jfzr.net.aoi;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class PositionStreamTest {
  private final SessionManager registry = new SessionManager();
  private final AtomicLong clock = new AtomicLong();
  private final VillagePositionStream stream =
      new VillagePositionStream(registry, this::forward, clock::get, 10.);
  private final Session viewer = seat(1, 0);
  private final Session near = seat(2, 100);
  private final Session middle = seat(3, 290);
  private final Session far = seat(4, 650);
  private final Session asleep = seat(5, 960);
  private final Session unknown = seat(6, 80);
  private final Session[] seats = {viewer, near, middle, far, asleep, unknown};
  private int tick;
  private int receipts;

  private static void require(boolean good, String message) {
    if (!good) {
      throw new AssertionError(message);
    }
  }

  private static RoleBusinessFrames.Scene scene(int serial, float x) {
    return new RoleBusinessFrames.Scene(serial, 1, 1, "town", x, 2, 0, 0, 0, 1, 1, 1, 1, 4, false, true);
  }

  private Session seat(int serial, float x) {
    var loop = new EmbeddedChannel();
    loop.freezeTime();
    var actor = new Session(Integer.toString(serial), loop, Stage.GAME);
    actor.characterId(100 + serial);
    actor.playerSerial(serial);
    actor.sceneIdentity(scene(serial, x));
    actor.villageEntry(true);
    actor.currentStage("Town");
    actor.combatSector("Square");
    actor.identityFrameSent(true);
    actor.villageASent(true);
    registry.add(actor);
    return actor;
  }

  private void forward(Session target, Packet packet) {
    require(target == viewer && packet.opcode() == 3872, "wrong recipient or update");
    require(((EmbeddedChannel) target.channel()).writeOutbound(packet), "no outbound packet");
  }

  private void introduce(Session actor) {
    stream.introduced(viewer, actor, actor.sceneIdentity(), actor.scenePosition(), actor.sceneDirection());
  }

  private static Map<Integer, Float> decode(Packet packet) {
    var decoded = StageLifecycleNativeCodec.decode(3872, packet.body()).values();
    byte[] canonical = StageLifecycleNativeCodec.encode(3872, decoded);
    require(Arrays.equals(canonical, packet.body()), "wire round trip");
    var result = new HashMap<Integer, Float>();
    for (Object item : (List<?>) decoded.get("Positions")) {
      Map<?, ?> value = (Map<?, ?>) ((Map<?, ?>) item).get("Value");
      int serial = ((Number) value.get("Serial")).intValue();
      Map<?, ?> coords = (Map<?, ?>) value.get("Position");
      float y = ((Number) coords.get("Y")).floatValue();
      require(result.put(serial, y) == null, "duplicate peer");
    }
    return result;
  }

  private Map<Integer, Float> advance() {
    tick++;
    long target = (tick * 1_000_000_000L + 59) / 60;
    long elapsed = target - clock.getAndSet(target);
    var channel = (EmbeddedChannel) viewer.channel();
    channel.advanceTimeBy(elapsed, TimeUnit.NANOSECONDS);
    channel.runScheduledPendingTasks();
    channel.runPendingTasks();
    channel.checkException();
    Packet encoded = channel.readOutbound();
    require(channel.readOutbound() == null, "multiple updates in one tick");
    if (encoded == null) {
      return Map.of();
    }
    receipts++;
    return decode(encoded);
  }

  private void change(Session actor, float stamp) {
    float[] point = actor.scenePosition();
    point[1] = stamp;
    actor.scenePosition(point);
    stream.changed(actor);
  }

  private void rates() {
    introduce(near);
    introduce(middle);
    introduce(far);
    introduce(asleep);
    for (int index = 1; index <= 120; index++) {
      for (Session item : seats) {
        change(item, -index);
        change(item, index);
      }
      Map<Integer, Float> expected = new HashMap<>();
      expected.put(2, (float) index);
      if (index % 3 == 0) {
        expected.put(3, (float) index);
      }
      if (index % 12 == 0) {
        expected.put(4, (float) index);
      }
      Map<Integer, Float> result = advance();
      require(expected.equals(result), "coalescing or phase changed at " + index + ": " + result);
    }
    require(receipts == 120, "missing full-rate updates");
  }

  private void trailing() {
    change(far, 121);
    for (int i = 1; i < 12; i++) {
      require(advance().isEmpty(), "far actor woke early");
    }
    require(advance().equals(Map.of(4, 121f)), "trailing value lost when reports stopped");
    require(advance().isEmpty(), "repeated trailing value");
  }

  private void lifecycle() {
    change(near, 901);
    near.combatSector("East");
    require(advance().isEmpty(), "cross-sector update");
    near.combatSector("Square");
    change(near, 902);
    require(advance().isEmpty(), "automatic readmission");
    introduce(near);
    change(near, 903);
    viewer.sceneIdentity(scene(1, 0));
    require(advance().isEmpty(), "stale viewer event");
    introduce(near);
    change(near, 904);
    stream.forget(near);
    require(advance().isEmpty(), "removed subject");
    introduce(near);
    change(near, 905);
    require(advance().equals(Map.of(2, 905f)), "legitimate readmission lost");
    change(near, 906);
    stream.forget(viewer);
    require(advance().isEmpty(), "removed observer");
    introduce(near);
    change(near, 907);
    near.identityFrameSent(false);
    require(advance().isEmpty(), "identity withdrawn");
  }

  private void close() {
    for (Session seat : seats) {
      stream.forget(seat);
      require(!((EmbeddedChannel) seat.channel()).finishAndReleaseAll(), "pending frame");
    }
  }

  public static void main(String[] args) {
    var example = new PositionStreamTest();
    try {
      example.rates();
      example.trailing();
      example.lifecycle();
      System.out.println("village coalescing 120 + 40 + 10, delayed tail and positive reentry verified");
    } finally {
      example.close();
    }
  }
}
