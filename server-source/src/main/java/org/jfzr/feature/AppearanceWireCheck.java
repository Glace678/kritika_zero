// 【模块职责】离线核对时装可见性、颜色和渲染槽位的协议快照。
// 【上游入口与下游输出】CLI 读取合成场景文件，以 RoleScenePlayerNativeCodec 解码。
// 【线程模型与不变量】独立运行只比较输入，不将显示对齐当成落库成功。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更槽位或颜色字段应保留隐藏及不同通道的回归。

package org.jfzr.feature;

import java.nio.file.*;
import java.util.*;
import org.jfzr.protocol.*;

/** Tests only: independently consume complete native TCP bodies saved by the loopback client. */
public final class AppearanceWireCheck {
  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> m(Object value) {
    return (Map<String, Object>) value;
  }

  private static List<?> list(Map<String, Object> lookup, String key) {
    return (List<?>) lookup.get(key);
  }

  private static long integer(Object value) {
    return ((Number) value).longValue();
  }

  private static void verifyScene(Path dir, int slot, String[] args) throws Exception {
    var scene =
        RoleScenePlayerNativeCodec.decode(Files.readAllBytes(dir.resolve("scene.bin"))).values();
    boolean av = false, pt = false;
    for (Object value : list(scene, "MinimumEquipRenderInfos")) {
      var pair = m(value);
      var key = m(pair.get("Key"));
      var lookup = m(pair.get("Value"));
      if (integer(key.get("Tab")) == 1 && integer(key.get("Slot")) == slot) {
        check(
            args[2].equals(lookup.get("ItemId")) && integer(lookup.get("IsVisible")) == 1,
            "scene visible avatar");
        var currentLookup = m(list(lookup, "ChannelColors").get(0));
        String[] rgba = {"R", "G", "B", "A"};
        for (int i = 0; i < 4; i++) {
          check(
              Float.compare(
                      ((Number) currentLookup.get(rgba[i])).floatValue(),
                      Float.parseFloat(args[6 + i]))
                  == 0,
              "scene dye " + rgba[i]);
        }
        av = true;
      }
      if (integer(key.get("Tab")) == 3 && integer(key.get("Slot")) == 0) {
        check(
            args[3].equals(lookup.get("ItemId")) && args[4].equals(lookup.get("PetInfoId")),
            "scene pet definition");
        pt = true;
      }
    }
    check(av && pt, "both native render entries");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Path.of(args[0]);
    int slot = Integer.parseInt(args[1]), expectedHash = ItemHash.of(args[2]);
    var groups =
        RolePartialNativeCodec.decode(48117, Files.readAllBytes(dir.resolve("groups.bin")))
            .values();
    var avatar = m(m(list(m(list(groups, "EquipItems").get(1)), "Value").get(slot)).get("Item"));
    check(
        integer(avatar.get("ItemHash")) == Integer.toUnsignedLong(expectedHash),
        "selection item hash");
    var tint = list(avatar, "DyePartColors");
    check(
        tint.size() == 1
            && integer(m(tint.get(0)).get("Key")) == 0
            && integer(m(tint.get(0)).get("Value")) == 1,
        "persistent native selection dye");
    var pet = m(m(list(m(list(groups, "EquipItems").get(3)), "Value").get(0)).get("Item"));
    check(
        integer(pet.get("ItemHash")) == Integer.toUnsignedLong(ItemHash.of(args[3])),
        "selection pet item hash");
    verifyScene(dir, slot, args);
    var gd =
        m(
            GuildCodec.decode(21060, Files.readAllBytes(dir.resolve("guild.bin")))
                .values()
                .get("MyGuild"));
    var skills = list(gd, "Skills");
    check(!skills.isEmpty(), "guild skill list");
    var sk = m(m(skills.get(0)).get("Value"));
    check(
        args[5].equals(sk.get("Id"))
            && integer(sk.get("Level")) > 0
            && integer(gd.get("UsedSp")) > 0,
        "guild passive rank and SP");
    System.out.println(
        "AppearanceWireCheck: selection hashes and dye, scene visibility/color/pet,"
            + " guild native rank and spent SP");
  }
}
