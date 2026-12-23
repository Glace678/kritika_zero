// 【模块职责】维护背包恢复、装备版本和已发布状态。
// 【上游入口与下游输出】Session 为装备或属性展示处理器传递当前会话视图。
// 【线程模型与不变量】不共享其他连接的版本、恢复队列或展示缓存。
// 【安全修改指南（供人类与轻量 AI 阅读）】验证穿脱后发布和第二会话隔离。
// Inventory restore, equipment revisions and published status projections.
// Updated on the owning game session event loop; field visibility semantics are unchanged.
package org.jfzr.session;

import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.dao.EquipmentSnapshot;

final class SessionEquipmentView {
  private int pendingInventoryRestore;
  private volatile boolean playerSelected;
  private EquipmentSnapshot equipmentSnapshot;
  private String equipmentPublishedRevision;
  private String actorStatusPublishedRevision;
  private Map<String, Double> actorStatusValues = Map.of();
  private boolean equipmentWatchStarted;
  private final Map<Long, String> equipmentListRevisions = new LinkedHashMap<>();

  int pendingInventoryRestore() {
    return this.pendingInventoryRestore;
  }

  void pendingInventoryRestore(int inputPendingInventoryRestore) {
    this.pendingInventoryRestore = inputPendingInventoryRestore;
  }

  boolean playerSelected() {
    return this.playerSelected;
  }

  EquipmentSnapshot equipmentSnapshot() {
    return this.equipmentSnapshot;
  }

  void equipmentSnapshot(EquipmentSnapshot inputEquipmentSnapshot) {
    this.equipmentSnapshot = inputEquipmentSnapshot;
  }

  String equipmentPublishedRevision() {
    return this.equipmentPublishedRevision;
  }

  void equipmentPublishedRevision(String inputEquipmentPublishedRevision) {
    this.equipmentPublishedRevision = inputEquipmentPublishedRevision;
  }

  String actorStatusPublishedRevision() {
    return this.actorStatusPublishedRevision;
  }

  void actorStatusPublishedRevision(String inputActorStatusPublishedRevision) {
    this.actorStatusPublishedRevision = inputActorStatusPublishedRevision;
  }

  Map<String, Double> actorStatusValues() {
    return this.actorStatusValues;
  }

  void actorStatusValues(Map<String, Double> statusValues) {
    this.actorStatusValues = Map.copyOf(statusValues);
  }

  boolean equipmentWatchStarted() {
    return this.equipmentWatchStarted;
  }

  Map<Long, String> equipmentListRevisions() {
    return this.equipmentListRevisions;
  }

  void equipmentWatchStarted(boolean inputEquipmentWatchStarted) {
    this.equipmentWatchStarted = inputEquipmentWatchStarted;
  }

  void playerSelected(boolean inputPlayerSelected) {
    this.playerSelected = inputPlayerSelected;
  }
}
