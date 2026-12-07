package org.jfzr.economy;

import java.sql.*;
import org.jfzr.data.Database;

/** Command is evaluated after SQLite has granted the write reservation. No network IO here. */
final class EconomyTransaction {
    interface Work<T> { T run(Connection c) throws Exception; }
    static <T>T write(Database db,Work<T> work) throws Exception {
        try(Connection c=db.open();Statement tx=c.createStatement()){
            tx.execute("BEGIN IMMEDIATE");
            try {T result=work.run(c);tx.execute("COMMIT");return result;}
            catch(Exception|Error original){try{tx.execute("ROLLBACK");}catch(SQLException rollback){original.addSuppressed(rollback);}throw original;}
        }
    }
    static long wallet(Connection c,long owner) throws SQLException{
        try(PreparedStatement q=c.prepareStatement("SELECT gold FROM game_character WHERE id=?")){
            q.setLong(1,owner);try(ResultSet r=q.executeQuery()){if(!r.next())throw new IllegalArgumentException("Unknown role");return r.getLong(1);}
        }
    }
    static long gold(Connection c,long owner,long delta)throws SQLException{
        long old=wallet(c,owner),next=Math.addExact(old,delta);
        if(next<0||next>Integer.MAX_VALUE)throw new IllegalArgumentException("Insufficient gold or wallet limit");
        try(var q=c.prepareStatement("UPDATE game_character SET gold=? WHERE id=? AND gold=?")){
            q.setLong(1,next);q.setLong(2,owner);q.setLong(3,old);if(q.executeUpdate()!=1)throw new SQLException("Wallet not updated");
        }return next;
    }
    static int change(Connection c,String sql,Object... args)throws SQLException{
        try(var q=c.prepareStatement(sql)){for(int i=0;i<args.length;i++)q.setObject(i+1,args[i]);return q.executeUpdate();}
    }
    static long lastId(Connection c)throws SQLException{
        try(var q=c.createStatement();var rs=q.executeQuery("SELECT last_insert_rowid()")){rs.next();return rs.getLong(1);}
    }
    private EconomyTransaction(){}
}
