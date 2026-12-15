// 【模块职责】定义连接可处于的服务阶段及默认端口标识。
// 【上游入口与下游输出】启动层和处理器通过枚举选择监听映射及显示标签。
// 【线程模型与不变量】枚举描述固定，不能在单次会话中修改全局默认值。
// 【安全修改指南（供人类与轻量 AI 阅读）】改映射后复编所有引用并检查正常阶段选择。
package org.jfzr.session;

public enum Stage {
  WORLD_STATUS("worldstatus", 39038),
  GATEWAY("gateway", 39036),
  GAME("game", 39035);

  private final String label;
  private final int defaultPort;

  private Stage(String nullxx, int nullxxx) {
    this.label = nullxx;
    this.defaultPort = nullxxx;
  }

  public String label() {
    return this.label;
  }

  public int defaultPort() {
    return this.defaultPort;
  }
}
