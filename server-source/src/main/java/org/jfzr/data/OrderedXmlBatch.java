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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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
    if (workers == 1 || sorted.size() < 4) {
      var reader = newReader.get();
      for (Path path : sorted) {
        consume.accept(reader.apply(path));
      }
      return;
    }
    var threads = Thread.ofPlatform().daemon().name("catalog-xml-", 0).factory();
    try (var pool = Executors.newFixedThreadPool(workers, threads)) {
      try {
        visitGroups(sorted, newReader, consume, workers, pool);
      } catch (RuntimeException | Error failure) {
        // A failed private builder cannot use pending documents. Release its sibling reads before closing.
        pool.shutdownNow();
        throw failure;
      }
    } catch (CompletionException failure) {
      if (failure.getCause() instanceof RuntimeException original) {
        throw original;
      }
      throw failure;
    }
  }

  private static <T> void visitGroups(List<Path> sorted, Supplier<Function<Path, T>> newReader,
      Consumer<T> consume, int workers, ExecutorService pool) {
    var readers = ThreadLocal.withInitial(newReader);
    int batch = Math.clamp(Math.ceilDiv(sorted.size(), workers * 8), 1, 8);
    var pending = new ArrayDeque<CompletableFuture<List<T>>>();
    for (int first = 0; first < sorted.size(); first += batch) {
      if (pending.size() == workers * 2) {
        pending.removeFirst().join().forEach(consume);
      }
      var group = sorted.subList(first, Math.min(sorted.size(), first + batch));
      pending.addLast(CompletableFuture.supplyAsync(() -> parse(group, readers.get()), pool));
    }
    while (!pending.isEmpty()) {
      pending.removeFirst().join().forEach(consume);
    }
  }

  private static <T> List<T> parse(List<Path> group, Function<Path, T> reader) {
    var result = new ArrayList<T>(group.size());
    for (Path path : group) {
      result.add(reader.apply(path));
    }
    return result;
  }
}
