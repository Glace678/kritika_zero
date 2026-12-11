package org.jfzr.handler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiPredicate;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/**
 * 游戏阶段（{@code Stage.GAME}）声明式操作码分发器。
 * <p>采用 65536 槽位 O(1) 直接索引路由表结合不可变 {@link Map} 路由视图、前置拦截器链与动态扩展路由钩子，
 * 支持阶段 2 无侵入挂载 {@code P5ProtocolRouter} 等扩展协议路由器。
 */
public final class OpcodeDispatcher {
  private static final int OPCODE_SPACE = 65536;

  /** 单一操作码精确路由处理器。 */
  @FunctionalInterface
  public interface OpcodeRoute {
    /**
     * 处理指定会话的上行协议包。
     *
     * @param session 当前客户端会话
     * @param packet 已解码的上行协议包
     */
    void handle(Session session, Packet packet);
  }

  /** 前置或领域级数据包拦截器，返回 {@code true} 表示已消费该包并终止后续路由。 */
  @FunctionalInterface
  public interface PacketInterceptor {
    /**
     * 尝试拦截并消费上行协议包。
     *
     * @param context 游戏全局上下文
     * @param session 当前客户端会话
     * @param packet 上行协议包
     * @return 若已处理并短路后续分发则返回 {@code true}
     */
    boolean intercept(GameContext context, Session session, Packet packet);
  }

  /** 阶段扩展协议路由器钩子（供阶段 2 挂载 {@code P5ProtocolRouter} 等扩展模块）。 */
  @FunctionalInterface
  public interface ExtensionRouter {
    /**
     * 尝试路由扩展协议包。
     *
     * @param context 游戏全局上下文
     * @param session 当前客户端会话
     * @param packet 上行协议包
     * @return 若扩展路由器已消费该包则返回 {@code true}
     */
    boolean tryRoute(GameContext context, Session session, Packet packet);
  }

  /** 未命中任何声明式路由或拦截器时的兜底处理器。 */
  @FunctionalInterface
  public interface FallbackRoute {
    /**
     * 处理未显式注册的上行协议包。
     *
     * @param context 游戏全局上下文
     * @param session 当前客户端会话
     * @param packet 上行协议包
     */
    void handle(GameContext context, Session session, Packet packet);
  }

  private final GameContext context;
  private final OpcodeRoute[] fastRoutes;
  private final Map<Integer, OpcodeRoute> routeMap;
  private final List<PacketInterceptor> preInterceptors;
  private final List<PacketInterceptor> domainInterceptors;
  private final CopyOnWriteArrayList<ExtensionRouter> extensionRouters = new CopyOnWriteArrayList<>();
  private final FallbackRoute fallbackRoute;

  private OpcodeDispatcher(
      GameContext context,
      OpcodeRoute[] fastRoutes,
      Map<Integer, OpcodeRoute> routeMap,
      List<PacketInterceptor> preInterceptors,
      List<PacketInterceptor> domainInterceptors,
      FallbackRoute fallbackRoute) {
    this.context = Objects.requireNonNull(context, "context");
    this.fastRoutes = fastRoutes;
    this.routeMap = routeMap;
    this.preInterceptors = preInterceptors;
    this.domainInterceptors = domainInterceptors;
    this.fallbackRoute = Objects.requireNonNull(fallbackRoute, "fallbackRoute");
  }

  /**
   * 创建绑定到指定 {@link GameContext} 的分发器构建器。
   *
   * @param context 游戏全局上下文
   * @return 构建器实例
   */
  public static Builder builder(GameContext context) {
    return new Builder(context);
  }

  /**
   * 注册外部扩展协议路由器钩子（例如阶段 2 {@code S03} 的 {@code P5ProtocolRouter}）。
   * <p>扩展路由器在前置旁路与 P4 特性路由之后、既有领域拦截器与操作码表之前执行。
   *
   * @param router 扩展协议路由器
   */
  public void registerExtensionRouter(ExtensionRouter router) {
    Objects.requireNonNull(router, "router");
    this.extensionRouters.addIfAbsent(router);
  }

  /**
   * 注册仅依赖 {@link Session} 与 {@link Packet} 的轻量扩展路由器钩子。
   *
   * @param sessionRouter 双参数扩展路由断言
   */
  public void registerExtensionRouter(BiPredicate<Session, Packet> sessionRouter) {
    Objects.requireNonNull(sessionRouter, "sessionRouter");
    this.extensionRouters.add((ignoredContext, session, packet) -> sessionRouter.test(session, packet));
  }

  /**
   * 返回当前已挂载的不可变扩展路由器列表快照。
   *
   * @return 扩展路由器列表
   */
  public List<ExtensionRouter> extensionRouters() {
    return List.copyOf(this.extensionRouters);
  }

  /**
   * 返回声明式操作码到路由处理器的不可变映射视图。
   *
   * @return 不可变路由映射表
   */
  public Map<Integer, OpcodeRoute> routes() {
    return this.routeMap;
  }

  /**
   * 判断指定 16 位无符号操作码是否已声明精确路由。
   *
   * @param opcode 协议操作码
   * @return 若存在精确路由则返回 {@code true}
   */
  public boolean hasRoute(int opcode) {
    return opcode >= 0 && opcode < OPCODE_SPACE && this.fastRoutes[opcode] != null;
  }

  /**
   * 执行完整上行包分发流水线：前置拦截链 → 扩展路由器钩子 → 领域拦截链 → O(1) 操作码路由表 → 兜底处理。
   *
   * @param session 当前客户端会话
   * @param packet 上行协议包
   */
  public void dispatch(Session session, Packet packet) {
    for (PacketInterceptor interceptor : this.preInterceptors) {
      if (interceptor.intercept(this.context, session, packet)) {
        return;
      }
    }
    for (ExtensionRouter router : this.extensionRouters) {
      if (router.tryRoute(this.context, session, packet)) {
        return;
      }
    }
    for (PacketInterceptor interceptor : this.domainInterceptors) {
      if (interceptor.intercept(this.context, session, packet)) {
        return;
      }
    }
    int opcode = packet.opcode();
    if (opcode >= 0 && opcode < OPCODE_SPACE) {
      OpcodeRoute route = this.fastRoutes[opcode];
      if (route != null) {
        route.handle(session, packet);
        return;
      }
    }
    this.fallbackRoute.handle(this.context, session, packet);
  }

  /** {@link OpcodeDispatcher} 的声明式构建器，在构建期校验操作码范围与重复注册。 */
  public static final class Builder {
    private final GameContext context;
    private final OpcodeRoute[] fastRoutes = new OpcodeRoute[OPCODE_SPACE];
    private final Map<Integer, OpcodeRoute> routeEntries = new LinkedHashMap<>();
    private final List<PacketInterceptor> preInterceptors = new ArrayList<>();
    private final List<PacketInterceptor> domainInterceptors = new ArrayList<>();
    private FallbackRoute fallbackRoute = (ignoredContext, ignoredSession, ignoredPacket) -> {};

    private Builder(GameContext context) {
      this.context = Objects.requireNonNull(context, "context");
    }

    /** 追加高优先级前置拦截器（如帧诊断、P4 路由与位移旁路观察器）。 */
    public Builder addPreInterceptor(PacketInterceptor interceptor) {
      this.preInterceptors.add(Objects.requireNonNull(interceptor, "interceptor"));
      return this;
    }

    /** 追加领域级组合拦截器（在扩展路由器之后、精确操作码表之前执行）。 */
    public Builder addDomainInterceptor(PacketInterceptor interceptor) {
      this.domainInterceptors.add(Objects.requireNonNull(interceptor, "interceptor"));
      return this;
    }

    /** 注册单个 16 位无符号操作码的精确路由，若重复注册则立即抛出异常以杜绝隐式覆盖。 */
    public Builder route(int opcode, OpcodeRoute route) {
      Objects.requireNonNull(route, "route");
      if (opcode < 0 || opcode >= OPCODE_SPACE) {
        throw new IllegalArgumentException("Opcode out of uint16 range: " + opcode);
      }
      if (this.fastRoutes[opcode] != null) {
        throw new IllegalStateException("Duplicate opcode route registration: " + opcode);
      }
      this.fastRoutes[opcode] = route;
      this.routeEntries.put(opcode, route);
      return this;
    }

    /** 将同一路由处理器批量绑定到多个操作码。 */
    public Builder routes(OpcodeRoute route, int... opcodes) {
      Objects.requireNonNull(route, "route");
      for (int opcode : opcodes) {
        this.route(opcode, route);
      }
      return this;
    }

    /** 设置未命中路由时的兜底处理器。 */
    public Builder fallback(FallbackRoute fallback) {
      this.fallbackRoute = Objects.requireNonNull(fallback, "fallback");
      return this;
    }

    /** 构建不可变的 {@link OpcodeDispatcher} 实例。 */
    public OpcodeDispatcher build() {
      return new OpcodeDispatcher(
          this.context,
          this.fastRoutes.clone(),
          Collections.unmodifiableMap(new LinkedHashMap<>(this.routeEntries)),
          List.copyOf(this.preInterceptors),
          List.copyOf(this.domainInterceptors),
          this.fallbackRoute);
    }
  }
}
