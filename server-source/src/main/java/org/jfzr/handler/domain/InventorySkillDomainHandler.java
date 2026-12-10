package org.jfzr.handler.domain;

import java.util.Objects;
import org.jfzr.feature.DyePointService;
import org.jfzr.feature.FeatureHandler;
import org.jfzr.feature.InventoryActions;
import org.jfzr.feature.PackageUseService;
import org.jfzr.game.GameContext;
import org.jfzr.game.ReviveSync;
import org.jfzr.handler.OpcodeDispatcher;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.QuickSlotBuilder;
import org.jfzr.protocol.SkillBarChangePacket;
import org.jfzr.session.Session;
import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 背包操作、技能快捷栏配置、礼包拆包、染料点购买、复活同步与商城外围上行领域处理器。
 */
public final class InventorySkillDomainHandler {
  private static final Logger log = LoggerFactory.getLogger(InventorySkillDomainHandler.class);
  private static final int OP_MOVE_ITEM = 3174;
  private static final int OP_PACKAGE_OPEN = 45342;
  private static final int OP_USE_ITEM = 48065;
  private static final int OP_REVIVE = 48993;
  private static final int OP_DYE_POINT_PURCHASE = 57398;
  private static final int OP_SKILL_BAR_CHANGE = 65242;
  private static final int F_QUICK_SLOT_ACK = 6267;

  private final GameContext ctx;
  private final FeatureHandler features;
  private final InventoryActions inventoryActions;

  public InventorySkillDomainHandler(DomainPacketSupport support, InventoryActions inventoryActions) {
    Objects.requireNonNull(support, "support");
    this.ctx = support.context();
    this.features = support.features();
    this.inventoryActions = Objects.requireNonNull(inventoryActions, "inventoryActions");
  }

  /** 注册背包、物品、染料、技能栏与复活领域操作码。 */
  public void registerRoutes(OpcodeDispatcher.Builder builder) {
    builder
        .route(OP_MOVE_ITEM, this::onMoveItem)
        .route(OP_PACKAGE_OPEN, (session, packet) -> PackageUseService.open(this.ctx, session, packet))
        .route(OP_USE_ITEM, this.features::onUseItem)
        .route(OP_REVIVE, (session, packet) -> ReviveSync.handle(this.ctx, session, packet.body()))
        .route(OP_DYE_POINT_PURCHASE, (session, packet) -> DyePointService.purchase(this.ctx, session, packet))
        .route(OP_SKILL_BAR_CHANGE, this::onSkillBarChange)
        .routes(this.inventoryActions::handle, 51357, 58586)
        .routes(
            this.features::onUplink,
            16273, 23526, 25353, 32119, 38279, 39909, 47580, 49569, 49933, 60853);
  }

  private void onMoveItem(Session session, Packet packet) {
    log.info("[move] ★C2S 0x0C66 Move len={} body={}", packet.bodyLength(), Hex.toHex(packet.body(), 0, packet.bodyLength()));
    this.features.onMoveItem(session, packet);
  }

  private void onSkillBarChange(Session session, Packet packet) {
    SkillBarChangePacket.Result parsed = SkillBarChangePacket.parse(packet.body());
    if (parsed == null) {
      log.warn("[Game] !0xFEDA 技能栏位包结构不合法 ({}B)", packet.bodyLength());
      return;
    }
    int characterId = session.characterId();
    if (characterId <= 0) {
      log.warn("[Game] !0xFEDA 无当前角色，忽略 slot={}", parsed.slot());
      return;
    }
    if (parsed.empty()) {
      String previousSkill = this.ctx.classSkills().clearSlotAt((long) characterId, parsed.slot());
      byte[] ack = QuickSlotBuilder.build(parsed.slot(), "SKILL", null);
      if (ack != null) {
        this.ctx.sendPacket(session, new Packet(F_QUICK_SLOT_ACK, ack));
        log.info("[Game]   ★0x187B 置空应答 slot={} (原技能={}) ({}B)",
            parsed.slot(), previousSkill == null ? "(空)" : previousSkill, ack.length);
      } else {
        log.warn("[Game] !0x187B 置空应答构建失败 slot={}", parsed.slot());
      }
      return;
    }
    this.ctx.classSkills().setSlotOrder((long) characterId, parsed.name(), parsed.slot());
    log.info("[Game]   ★0xFEDA 技能栏位 {} <- {} (角色 {})",
        parsed.outsideBar() ? "栏外" : parsed.slot(), parsed.name(), characterId);
    if (parsed.outsideBar()) {
      log.info("[Game]   ★0xFEDA {} 已移出技能栏", parsed.name());
      return;
    }
    byte[] ack = QuickSlotBuilder.build(parsed.slot(), "SKILL", parsed.name());
    if (ack == null) {
      log.warn("[Game] !0x187B 应答构建失败 slot={} skill={}", parsed.slot(), parsed.name());
    } else {
      this.ctx.sendPacket(session, new Packet(F_QUICK_SLOT_ACK, ack));
      log.info("[Game]   ★0x187B 快捷栏应答 slot={} skill={} ({}B)", parsed.slot(), parsed.name(), ack.length);
    }
  }
}
