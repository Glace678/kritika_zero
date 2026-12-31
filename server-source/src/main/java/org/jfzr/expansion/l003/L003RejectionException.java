/* 【模块职责】承载 L003 转职鉴权器的结构化业务拒单异常并触发事务回滚。
 * 【上游入口与下游输出】由 L003 鉴权组件抛出，供 WriteTxn 事务边界捕获回滚并向协议层返回错误码。
 * 【线程模型与不变量】不可变运行时异常；code 字段永不为 null。
 * 【安全修改指南（供人类与轻量 AI 阅读）】异常仅用于业务拒单，不可吞掉 SQLException；修改后运行 L003VoucherAndLineageTest。
 */

package org.jfzr.expansion.l003;

import java.util.Objects;

public final class L003RejectionException extends RuntimeException {
  private static final long serialVersionUID = 1L;
  private final L003ErrorCode errorCode;

  public L003RejectionException(L003ErrorCode errorCode, String message) {
    super(Objects.requireNonNull(message, "message"));
    this.errorCode = Objects.requireNonNull(errorCode, "errorCode");
  }

  public L003ErrorCode errorCode() {
    return errorCode;
  }
}
