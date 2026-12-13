package org.jfzr.admin;

import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;

/** One writer, bounded backlog, separate query-only WAL readers. No result before COMMIT. */
public final class SqliteWriteBatchEngine implements AutoCloseable {
    @FunctionalInterface public interface Job<T>{T run(Connection c)throws Exception;}
    private static final class Work<T> {
        final Job<T> fn;final boolean urgent;
        final CompletableFuture<T> future=new CompletableFuture<>();
        T value;Throwable failure;
        Work(Job<T> fn,boolean urgent){this.fn=fn;this.urgent=urgent;}
        void run(Connection c)throws Exception{value=fn.run(c);}
        void done(){if(failure==null)future.complete(value);else future.completeExceptionally(failure);}
    }
    private final Work<Void> shutdown=new Work<>(c->null,true);
    private final BlockingQueue<Work<?>> queue=new ArrayBlockingQueue<>(2048);
    private final ConcurrentLinkedQueue<Connection> readers=new ConcurrentLinkedQueue<>();
    private final Semaphore permits;
    private final List<Connection> leases=new ArrayList<>();
    private final Thread worker;
    private final Connection writer;
    private final AtomicBoolean stopped=new AtomicBoolean();
    private final LongAdder commits=new LongAdder(),bad=new LongAdder();
    private final int window;
    public SqliteWriteBatchEngine(Database db,int milliseconds,int readerCount)throws SQLException{
        if(milliseconds<5 || milliseconds>15 || readerCount<1 || readerCount>16)throw new IllegalArgumentException();
        permits=new Semaphore(readerCount);window=milliseconds;
        writer=db.open();
        try{
            for(int i=0;i<readerCount;i++){
                Connection r=db.open();leases.add(r);
                try(var s=r.createStatement()){s.execute("PRAGMA query_only=ON");}
                readers.add(r);
            }
        }catch(SQLException failure){
            for(Connection c:leases)c.close();writer.close();throw failure;
        }
        worker=Thread.ofPlatform().name("p9-WAL-writer").daemon(true).start(this::loop);
    }
    public int queued(){return queue.size();}
    public long commits(){return commits.sum();}
    public long errors(){return bad.sum();}
    public synchronized <T> CompletableFuture<T> submit(boolean immediate,Job<T> fn){
        var w=new Work<>(fn,immediate);
        if(stopped.get() || !queue.offer(w))w.future.completeExceptionally(new RejectedExecutionException("WAL queue full"));
        return w.future;
    }
    public <T> T write(boolean immediate,Job<T> job)throws Exception{
        if(Thread.currentThread()==worker)throw new IllegalStateException("recursive submission");
        try{return submit(immediate,job).get();}
        catch(ExecutionException e){if(e.getCause() instanceof Exception ex)throw ex;throw e;}
    }
    public <T> T read(Job<T> fn)throws Exception{
        if(stopped.get())throw new IllegalStateException("closed");
        permits.acquire();
        try{
            if(stopped.get())throw new IllegalStateException("closed");
            Connection c=readers.remove();
            try{return fn.run(c);}
            finally{readers.add(c);}
        }finally{permits.release();}
    }
    private void loop(){
        var batch=new ArrayList<Work<?>>(128);
        while(!stopped.get() || !queue.isEmpty()){
            try{
                Work<?> w=queue.take();if(w==shutdown)return;
                batch.add(w);long until=System.nanoTime()+window*1_000_000L;
                while(batch.size()<128 && !w.urgent && !stopped.get()){
                    long remaining=until-System.nanoTime();if(remaining<=0)break;
                    w=queue.poll(remaining,TimeUnit.NANOSECONDS);if(w==null || w==shutdown)break;
                    batch.add(w);
                }
                apply(batch);
            }catch(InterruptedException e){
                if(!batch.isEmpty())apply(batch);
            }finally{batch.clear();}
        }
    }
    private void apply(List<Work<?>> items){
        try(var tx=new WriteTxn(writer);var s=writer.createStatement()){
            for(var job:items){
                s.execute("SAVEPOINT p9_request");
                try{job.run(writer);}
                catch(Exception failure){
                    s.execute("ROLLBACK TO p9_request");job.failure=failure;
                    if(failure instanceof SQLException)bad.increment();
                }
                s.execute("RELEASE p9_request");
            }
            tx.commit();commits.increment();
        }catch(Throwable problem){
            bad.increment();for(var job:items)job.failure=problem;
        }
        for(var job:items)job.done();
    }
    @Override public void close()throws Exception{
        synchronized(this){
            if(!stopped.compareAndSet(false,true))return;
            // Never interrupt an in-flight commit. A full queue already guarantees a wake-up.
            queue.offer(shutdown);
        }
        worker.join();permits.acquire(leases.size());
        try{for(Connection r:leases)r.close();writer.close();}
        finally{permits.release(leases.size());}
    }
}
