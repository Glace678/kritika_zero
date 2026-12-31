// 【模块职责】定义 L003 转职券业务执行契约与事务提交结果，隔离协议层与 ACID 转职事务层。
// 【上游入口与下游输出】L003ClassChangeEndpoint 在完成解码后调用本契约；业务实现返回真实结果码与提交标记。
// 【线程模型与不变量】仅当 transactionCommitted==true 且 resultCode==0 时协议层才允许返回 Result=0，杜绝伪成功。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更执行结果字段时同步复跑 L003ProtocolCodecTest 与 L003 转职事务测试。

package org.jfzr.expansion.l003;

import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

/**
 * Transactional class-change execution contract invoked by {@link L003ClassChangeEndpoint}.
 *
 * <p>Callers MUST only return {@link ExecutionResult#committedSuccess()} after the underlying
 * ACID transaction (item consumption, class mutation, skill/equipment/status sync) has committed.
 */
@FunctionalInterface
public interface L003ClassChangeService {

  ExecutionResult execute(
      GameContext context, Session session, L003ClassChangeCodec.DecodedRequest request)
      throws Exception;

  record ExecutionResult(int resultCode, boolean transactionCommitted, String detail) {
    public static ExecutionResult committedSuccess() {
      return new ExecutionResult(L003ClassChangeCodec.RESULT_OK, true, "OK");
    }

    public static ExecutionResult rejected(int nonZeroErrorCode, String detail) {
      if (nonZeroErrorCode == L003ClassChangeCodec.RESULT_OK) {
        throw new IllegalArgumentException("Rejected class change must carry a non-zero error code");
      }
      return new ExecutionResult(
          nonZeroErrorCode, false, detail == null ? "rejected" : detail);
    }
  }
}
