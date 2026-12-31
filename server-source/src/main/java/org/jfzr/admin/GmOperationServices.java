// 【模块职责】绑定单个后台操作器使用的数据库及本地服务。
// 【上游入口与下游输出】LiveGmOperator 构造后把依赖交给已有事务与通知操作。
// 【线程模型与不变量】服务引用不跨管理实例共享，不承担权限决定。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整依赖连接时保持原授权入口与关闭顺序。
// Per-operator dependencies for actions after the existing authorization dispatcher.
// Only the owning operator supplies the audit writer; the audit implementation stays private.
package org.jfzr.admin;

import java.sql.*;
import java.util.*;
import java.util.function.BiConsumer;
import org.jfzr.data.Database;
import org.jfzr.data.SaveGuardianService;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import java.util.function.Supplier;

record GmOperationServices(Database db, SessionManager sessions, SqliteWriteBatchEngine sql,
    ServerTuning tuning, java.util.concurrent.atomic.AtomicLong mailSeq,
    Supplier<BiConsumer<Session, Packet>> localNotice, Supplier<BiConsumer<Session, Packet>> globalNotice,
    String auditSelect, AuditWriter audit, DeniedAuditWriter deniedAudit, SaveGuardianService sharedGuardian) {
  @FunctionalInterface
  interface AuditWriter {
    long append(Connection connection, AdminAuth.Login operator, String action, String target,
        Object before, Object after, String rollbackToken) throws Exception;
  }

  interface DeniedAuditWriter {
    void record(AdminAuth.Login operator, String action, String target,
        Map<String, Object> before, Map<String, Object> after);

    void recordCategorized(AdminAuth.Login operator, String action, String target,
        String reasonCategory, Map<String, Object> before, Map<String, Object> after);
  }
}
