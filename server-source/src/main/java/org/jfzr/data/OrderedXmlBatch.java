// 【模块职责】有界并行读取独立静态文档，按原文件顺序返回结果，不允许后完成者覆盖先登记者。
// 【上游入口与下游输出】关卡和 NPC 目录给出排序后的文件；每个工作线程独占解析器，调用方顺序合并。
// 【线程模型与不变量】低核串行，批次关闭线程池；任一文件失败则不发布半成品。
// 【安全修改指南（供人类与轻量 AI 阅读）】改变并行度前比对全部条目、重复 ID 顺序、真实启动时间与内存。
package org.jfzr.data;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

public final class OrderedXmlBatch {
  private OrderedXmlBatch() {}

  public static <T> List<T> read(List<Path> sorted, Supplier<Function<Path, T>> newReader) {
    var result = new ArrayList<T>(sorted.size());
    visit(sorted, newReader, result::add);
    return Collections.unmodifiableList(result);
  }

  /** Feed one private, unpublished builder in source order. A failed load must discard that builder. */
  public static <T> void visit(List<Path> sorted, Supplier<Function<Path, T>> newReader,
      Consumer<T> consume) {
    int cpus = Runtime.getRuntime().availableProcessors();
    int workers = Math.clamp((cpus - 2) / 2, 1, 3);
    visitInOrder(sorted, workers, 8, newReader, consume);
  }

  static <I, T> void visitInOrder(List<I> sorted, int workers, int maxBatch,
      Supplier<Function<I, T>> newReader, Consumer<T> consume) {
    checkCancelled();
    if (workers == 1 || sorted.size() < 4) {
      var reader = newReader.get();
      for (I source : sorted) {
        consume.accept(readSource(source, reader));
      }
      checkCancelled();
      return;
    }
    var threads = Thread.ofPlatform().daemon().name("catalog-xml-", 0).factory();
    try (var pool = Executors.newFixedThreadPool(workers, threads)) {
      try {
        visitGroups(sorted, newReader, consume, workers, maxBatch, pool);
      } catch (RuntimeException | Error failure) {
        // A failed private builder cannot use pending documents. Release its sibling reads before closing.
        pool.shutdownNow();
        throw failure;
      }
    }
  }

  private static <I, T> void visitGroups(List<I> sorted, Supplier<Function<I, T>> newReader,
      Consumer<T> consume, int workers, int maxBatch, ExecutorService pool) {
    var readers = ThreadLocal.withInitial(newReader);
    int batch = Math.clamp(Math.ceilDiv(sorted.size(), workers * 8), 1, maxBatch);
    var pending = new ArrayDeque<Future<List<T>>>();
    for (int first = 0; first < sorted.size(); first += batch) {
      if (pending.size() == workers * 2) {
        publish(awaitGroup(pending.removeFirst()), consume);
      }
      var group = sorted.subList(first, Math.min(sorted.size(), first + batch));
      pending.addLast(pool.submit(() -> parse(group, readers.get())));
    }
    while (!pending.isEmpty()) {
      publish(awaitGroup(pending.removeFirst()), consume);
    }
  }

  private static <T> void publish(List<T> batch, Consumer<T> consume) {
    for (T item : batch) {
      checkCancelled();
      consume.accept(item);
    }
    // Last ready group may not wait on a future again.
    checkCancelled();
  }

  private static <T> List<T> awaitGroup(Future<List<T>> pending) {
    try {
      return pending.get();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while loading the catalog", interrupted);
    } catch (ExecutionException transport) {
      var failure = transport.getCause();
      if (failure instanceof RuntimeException original) {
        throw original;
      }
      if (failure instanceof Error fatal) {
        throw fatal;
      }
      throw new IllegalStateException("Catalog reader failed", failure);
    }
  }

  private static <I, T> List<T> parse(List<I> group, Function<I, T> reader) {
    var result = new ArrayList<T>(group.size());
    for (I source : group) {
      result.add(readSource(source, reader));
    }
    return result;
  }

  private static <I, T> T readSource(I source, Function<I, T> reader) {
    checkCancelled();
    T item = reader.apply(source);
    // Some file readers return normally after interruption. Do not publish that partial batch.
    checkCancelled();
    return item;
  }

  private static void checkCancelled() {
    if (Thread.currentThread().isInterrupted()) {
      throw new CancellationException("Catalog batch cancelled");
    }
  }
}
