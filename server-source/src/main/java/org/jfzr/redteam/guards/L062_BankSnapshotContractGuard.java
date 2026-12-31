/* 【模块职责】隔离银行存取协议快照构建开关与 InventoryItemBusiness 绑定态/入参异常分级契约。
 * 【上游入口与下游输出】供 BankService（putItemWithSnapshot/takeItemWithSnapshot）与 InventoryItemBusiness 三参重载接线调用，委托 BackpackSender 生成协议快照。
 * 【线程模型与不变量】无状态纯静态守卫，严格复用调用方事务连接；buildBagDefinition=false 或 bagAfter=null 时绝不触碰 InventoryItemBusiness；未绑定必抛 IllegalStateException，入参非法必抛 IllegalArgumentException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L062_BankSnapshotContractTest 验证契约与异常分级。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureDb;

/**
 * 银行快照构建开关与异常分级防线胶囊（L062-R2-3）。
 *
 * <p>用于在非同步调用路径跳过 {@link BackpackSender#buildCommittedDefinition}，并将
 * {@code InventoryItemBusiness} 未绑定内部故障（{@link IllegalStateException}）与客户端参数错误
 * （{@link IllegalArgumentException}）严格隔离。
 */
public final class L062_BankSnapshotContractGuard {
  public static final String UNBOUND_PROVIDER_MESSAGE =
      "InventoryItemBusiness database provider is not bound";
  public static final String INVALID_SNAPSHOT_INPUT_MESSAGE =
      "Invalid inventory snapshot input";

  private L062_BankSnapshotContractGuard() {}

  /**
   * 仅当显式开启 {@code buildBagDefinition} 且 {@code bagAfter != null} 时在当前事务连接内构建协议快照。
   *
   * <p>普通非同步调用（{@code buildBagDefinition == false}）直接返回 {@code null}，不要求绑定
   * {@code InventoryItemBusiness}，也不中断业务事务。
   *
   * @param buildBagDefinition 是否需要构建客户端背包同步协议快照
   * @param connection 调用方当前持有的数据库事务连接
   * @param bagAfter 事务更新后的背包物品行（整堆存入清空时可为 {@code null}）
   * @return 开启且存在背包行时返回编码后的协议字节，否则返回 {@code null}
   * @throws IllegalArgumentException 当开启构建但连接、物品行或数量非法时抛出
   * @throws IllegalStateException 当底层提供方未绑定或持久化数据异常时抛出
   */
  public static byte[] buildOptionalBagDefinition(
      boolean buildBagDefinition, Connection connection, FeatureDb.InvRow bagAfter) {
    if (!buildBagDefinition || bagAfter == null) {
      return null;
    }
    requireValidSnapshotInput(connection, bagAfter, bagAfter.count());
    return BackpackSender.buildCommittedDefinition(connection, bagAfter);
  }

  /**
   * 校验 {@code InventoryItemBusiness} 单例已完成数据库绑定，未绑定时明确抛出 {@link IllegalStateException}。
   *
   * <p>与参数空校验抛出的 {@link IllegalArgumentException} 严格分离，避免 {@code BankSync.handle}
   * 将服务端未初始化内部故障误归类为普通客户端参数错误。
   *
   * @param boundInstance 当前绑定的 {@code InventoryItemBusiness} 实例
   * @param <T> 绑定实例类型
   * @return 非空的绑定实例
   * @throws IllegalStateException 当 {@code boundInstance == null} 时抛出
   */
  public static <T> T requireBoundBusiness(T boundInstance) {
    if (boundInstance == null) {
      throw new IllegalStateException(UNBOUND_PROVIDER_MESSAGE);
    }
    return boundInstance;
  }

  /**
   * 校验事务内背包快照构建入参的合法性，非法入参统一抛出 {@link IllegalArgumentException}。
   *
   * @param connection 当前事务连接
   * @param invRow 背包物品行
   * @param count 协议展示堆叠数量（允许为 0，禁止为负）
   * @throws IllegalArgumentException 当连接为空、物品行无效或数量为负时抛出
   */
  public static void requireValidSnapshotInput(
      Connection connection, FeatureDb.InvRow invRow, int count) {
    if (connection == null
        || invRow == null
        || invRow.id() <= 0L
        || invRow.itemId() == null
        || invRow.itemId().isBlank()
        || count < 0) {
      throw new IllegalArgumentException(INVALID_SNAPSHOT_INPUT_MESSAGE);
    }
  }
}
