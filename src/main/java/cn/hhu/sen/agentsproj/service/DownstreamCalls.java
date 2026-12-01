package cn.hhu.sen.agentsproj.service;

import cn.hhu.sen.agentsproj.config.SentinelConfig;
import cn.hhu.sen.agentsproj.config.TaskMdc;
import cn.hhu.sen.agentsproj.exception.RetryableWorkException;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

@Slf4j
@Component
public class DownstreamCalls {
    public enum Kind { GITHUB, LLM, MCP }

    private record Budget(Semaphore permits, Duration timeout) {
        Budget(int permits, Duration timeout) {
            this(new Semaphore(permits), timeout);
            if (permits <= 0 || timeout.isNegative() || timeout.isZero()) {
                throw new IllegalArgumentException("下游调用预算必须为正数");
            }
        }
    }

    private final ExecutorService executor;
    private final Map<Kind, Budget> budgets;

    public DownstreamCalls(@Qualifier("virtualThreadExecutor") ExecutorService executor,
                           @Value("${app.downstream.github-concurrency:16}") int githubConcurrency,
                           @Value("${app.downstream.llm-concurrency:4}") int llmConcurrency,
                           @Value("${app.downstream.mcp-concurrency:2}") int mcpConcurrency,
                           @Value("${app.downstream.github-timeout:35s}") Duration githubTimeout,
                           @Value("${app.downstream.llm-timeout:75s}") Duration llmTimeout,
                           @Value("${app.downstream.mcp-timeout:15s}") Duration mcpTimeout) {
        this.executor = executor;
        this.budgets = Map.of(Kind.GITHUB, new Budget(githubConcurrency, githubTimeout),
                Kind.LLM, new Budget(llmConcurrency, llmTimeout), Kind.MCP, new Budget(mcpConcurrency, mcpTimeout));
    }

    public <T> T call(Kind kind, Supplier<T> operation) {
        var budget = budgets.get(kind);
        var mdc = MDC.getCopyOfContextMap();
        var future = executor.submit(() -> TaskMdc.withContext(mdc, () -> {
            if (!budget.permits().tryAcquire()) {
                throw new RetryableWorkException(kind + "_BUSY", "下游并发预算已用尽", Duration.ofSeconds(1), null);
            }
            long start = System.nanoTime();
            try {
                return kind == Kind.LLM ? SentinelConfig.callLlm(operation) : operation.get();
            } finally {
                budget.permits().release();
                log.info("[Downstream] kind={} elapsedMs={}", kind,
                        Duration.ofNanos(System.nanoTime() - start).toMillis());
            }
        }));

        try {
            return future.get(budget.timeout().toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            log.warn("[Downstream] kind={} timeoutMs={}", kind, budget.timeout().toMillis());
            throw new RetryableWorkException(kind + "_TIMEOUT", "下游调用超时", Duration.ZERO, e);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("下游调用被取消", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            if (e.getCause() instanceof Error failure) {
                throw failure;
            }
            throw new IllegalStateException(e.getCause());
        }
    }
}
