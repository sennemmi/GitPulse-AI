package cn.hhu.sen.agentsproj.benchmark;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.concurrent.Future;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

class VirtualThreadBenchmarkTest {

    private static final int CONCURRENT_TASKS = 100;

    @Test
    void compareVirtualVsPlatformThreads() throws Exception {
        // Four parallel 500 ms sleeps simulate blocking I/O in both cases.
        // Only the outer executor changes. No network, broker, database, or model is exercised.
        Runnable ioTask = () -> {
            try {
                try (var inner = Executors.newVirtualThreadPerTaskExecutor()) {
                    var f1 = inner.submit(() -> { Thread.sleep(500); return 1; });
                    var f2 = inner.submit(() -> { Thread.sleep(500); return 2; });
                    var f3 = inner.submit(() -> { Thread.sleep(500); return 3; });
                    var f4 = inner.submit(() -> { Thread.sleep(500); return 4; });
                    f1.get(); f2.get(); f3.get(); f4.get();
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };

        System.out.println("=== 模拟 I/O：虚拟线程 vs 固定 20 平台线程 ===");
        System.out.printf("并发任务数: %d%n%n", CONCURRENT_TASKS);

        long platformTime = runWithExecutor(
                Executors.newFixedThreadPool(20), ioTask, CONCURRENT_TASKS, "平台线程（固定20线程池）");

        long virtualTime = runWithExecutor(
                Executors.newVirtualThreadPerTaskExecutor(), ioTask, CONCURRENT_TASKS, "虚拟线程");

        double speedup = (double) platformTime / virtualTime;
        System.out.printf("%n=== A/B 对比结论 ===%n");
        System.out.printf("平台线程总耗时: %6d ms%n", platformTime);
        System.out.printf("虚拟线程总耗时: %6d ms%n", virtualTime);
        System.out.printf("等量模拟任务总耗时之比: %.2fx%n", speedup);
    }

    private long runWithExecutor(ExecutorService executor, Runnable task,
                                  int count, String label) throws Exception {
        var futures = new ArrayList<Future<?>>(count);
        long start = System.nanoTime();
        try (executor) {
            for (int i = 0; i < count; i++) {
                futures.add(executor.submit(task));
            }
            for (var future : futures) {
                future.get();
            }
        }
        assertThat(futures).hasSize(count).allMatch(Future::isDone);
        long elapsed = (System.nanoTime() - start) / 1_000_000;
        System.out.printf("[%s] 完成 %d 任务，耗时 %d ms%n", label, count, elapsed);
        return elapsed;
    }
}
