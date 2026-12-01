package cn.hhu.sen.agentsproj.benchmark;

import cn.hhu.sen.agentsproj.exception.AiServiceException;
import cn.hhu.sen.agentsproj.support.OfflineCache;
import cn.hhu.sen.agentsproj.support.OfflineWorkflow;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TaskSuccessRateTest {
    @Test
    void injectsTransientFailuresOnColdKeysAndMeasuresActualRecovery() {
        try (var flow = new OfflineWorkflow()) {
            flow.cache.service.getOrAnalyze("fixture/warmup");
            var calls = new ConcurrentHashMap<String, Integer>();
            var injections = new AtomicInteger();
            List<String> ids = IntStream.range(0, 20).mapToObj(i -> "task-" + i).toList();
            var injectedKeys = IntStream.range(0, ids.size()).filter(i -> i % 3 == 0)
                    .mapToObj(i -> "fixture/" + ids.get(i)).toList();
            doAnswer(invocation -> {
                String repo = invocation.getArgument(0);
                int call = calls.merge(repo, 1, Integer::sum);
                if (injectedKeys.contains(repo) && call == 1) {
                    injections.incrementAndGet();
                    throw AiServiceException.timeout();
                }
                return OfflineCache.analysis(repo);
            }).when(flow.cache.research).run(anyString());

            ids.forEach(id -> flow.submit(id, "fixture/" + id));
            flow.publisher.dispatchDue();
            flow.deliver();

            var retrying = ids.stream().filter(id -> flow.task(id).getStatus().equals("RETRYING")).toList();
            assertThat(injections.get()).isEqualTo(7);
            assertThat(calls).hasSize(20);
            assertThat(retrying).hasSize(injections.get()).allSatisfy(id -> {
                assertThat(flow.task(id).getErrorMsg()).startsWith("AI_TIMEOUT:");
                assertThat(flow.task(id).getResultData()).isNull();
            });

            flow.clock.advance(Duration.ofSeconds(2));
            flow.publisher.dispatchDue();
            assertThat(flow.messages).hasSize(7).allSatisfy(message ->
                    assertThat(message.getExpectedTaskAttempt()).isEqualTo(1));
            flow.deliver();
            long successful = ids.stream().map(flow::task).filter(task -> "SUCCESS".equals(task.getStatus())).count();
            assertThat(successful).isEqualTo(20);
            assertThat(retrying).allSatisfy(id -> {
                assertThat(flow.task(id).getExecutionAttempt()).isEqualTo(2);
                assertThat(flow.task(id).getResultData()).contains("技术分析报告", "80/100");
                assertThat(flow.task(id).getErrorMsg()).isNull();
            });
            int totalCalls = calls.values().stream().mapToInt(Integer::intValue).sum();
            assertThat(totalCalls).isEqualTo(27);
            verify(flow.mq, times(27)).syncSend(anyString(), any(cn.hhu.sen.agentsproj.model.AgentTaskMessage.class), anyLong());
            System.out.printf("离线故障评测 任务=%d Research调用=%d 实际注入=%d 重投=%d 完整报告=%d%n",
                    ids.size(), totalCalls, injections.get(), retrying.size(), successful);
        }
    }
}
