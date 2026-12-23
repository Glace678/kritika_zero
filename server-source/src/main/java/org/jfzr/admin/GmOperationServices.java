// Per-operator dependencies for actions after the existing authorization dispatcher.
// Only the owning operator supplies the audit writer; the audit implementation stays private.
package org.jfzr.admin;

import java.sql.*;
import java.util.*;
import java.util.function.BiConsumer;
import org.jfzr.data.Database;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import java.util.function.Supplier;

record GmOperationServices(Database db, SessionManager sessions, SqliteWriteBatchEngine sql,
    ServerTuning tuning, java.util.concurrent.atomic.AtomicLong mailSeq,
    Supplier<BiConsumer<Session, Packet>> localNotice, Supplier<BiConsumer<Session, Packet>> globalNotice,
    String auditSelect, AuditWriter audit) {
  @FunctionalInterface
  interface AuditWriter {
    long append(Connection connection, AdminAuth.Login operator, String action, String target,
        Object before, Object after, String rollbackToken) throws Exception;
  }
}
