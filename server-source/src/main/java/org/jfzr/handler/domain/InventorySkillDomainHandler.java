package org.jfzr.handler.domain;

import java.util.Map;
import java.util.Objects;
import org.jfzr.feature.EquipmentActions;
import org.jfzr.feature.FeatureHandler;
import org.jfzr.feature.InventoryActions;
import org.jfzr.feature.PackageUseService;
import org.jfzr.feature.SkillActions;
import org.jfzr.game.GameContext;
import org.jfzr.handler.OpcodeDispatcher;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StatusBundleCodec;
import org.jfzr.session.Session;

/**
 * 背包、装备、消耗品礼包与技能业务域处理器。
 * <p>负责技能学习/重置/快捷栏绑定、装备穿脱与时装染色、背包物品移除与整理、
 * 礼包开启、消耗品使用、槽位交换以及战斗中主动技能施放的魔法值同步。
 */
public final class InventorySkillDomainHandler {
  private static final int OP_INVENTORY_REMOVE = 58586;
  private static final int OP_INVENTORY_SORT = 51357;
  private static final int OP_OPEN_PACKAGE = 45342;
  private static final int OP_USE_ITEM = 48065;
  private static final int OP_MOVE_ITEM = 3174;
  private static final int OP_USE_SKILL = 43422;
  private static final int F_STATUS_BUNDLE = 8730;

  private final GameContext context;
  private final FeatureHandler features;
  private final EquipmentActions equipmentActions;
  private final InventoryActions inventoryActions;
  private final SkillActions skillActions;

  /** 构造背包、装备与技能领域处理器。 */
  public InventorySkillDomainHandler(GameContext context, FeatureHandler features) {
    this.context = Objects.requireNonNull(context, "context");
    this.features = Objects.requireNonNull(features, "features");
    this.equipmentActions = new EquipmentActions(context);
    this.inventoryActions = new InventoryActions(context);
    this.skillActions = new SkillActions(context);
  }

  /** 将装备/技能拦截器及背包/消耗品操作码注册至声明式分发器。 */
  public void register(OpcodeDispatcher.Builder builder) {
    builder
        .addDomainInterceptor(this::tryIntercept)
        .routes(this.inventoryActions::handle, OP_INVENTORY_REMOVE, OP_INVENTORY_SORT)
        .route(OP_OPEN_PACKAGE, (session, packet) -> PackageUseService.open(this.context, session, packet))
        .route(OP_USE_ITEM, this.features::onUseItem)
        .route(OP_MOVE_ITEM, this.features::onMoveItem)
        .route(OP_USE_SKILL, this::onUseSkill);
  }

  private boolean tryIntercept(GameContext ignoredContext, Session session, Packet packet) {
    return this.skillActions.onPacket(session, packet)
        || this.equipmentActions.onPacket(session, packet);
  }

  private void onUseSkill(Session session, Packet packet) {
    if (session.stageRoom().combat().useSkill(session, packet.body())) {
      this.context.sendPacket(
          session,
          new Packet(F_STATUS_BUNDLE, StatusBundleCodec.build(session.playerSerial(), Map.of("Mp", session.combatPlayerMp()))));
    }
  }
}
