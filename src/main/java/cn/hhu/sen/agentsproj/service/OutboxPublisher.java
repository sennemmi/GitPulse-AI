package cn.hhu.sen.agentsproj.service;

import cn.hhu.sen.agentsproj.entity.OutboxMessage;
import cn.hhu.sen.agentsproj.model.AgentTaskMessage;
import cn.hhu.sen.agentsproj.repository.OutboxMessageRepository;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static cn.hhu.sen.agentsproj.entity.OutboxMessage.Status.*;

@Slf4j
@Service
public class OutboxPublisher {
    public static final String TOPIC = "AGENT_PIPELINE_TOPIC";

    private final OutboxMessageRepository outbox;
    private final WorkflowStore store;
    private final RocketMQTemplate mq;
    private final Clock clock;
    private final int maxAttempts;
    private final long sendTimeoutMs;
    private final ThreadPoolExecutor fastPath = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64), Thread.ofVirtual().name("outbox-", 0).factory());

    public OutboxPublisher(OutboxMessageRepository outbox, WorkflowStore store, RocketMQTemplate mq,
                           Clock clock, @Value("${app.workflow.outbox-max-attempts:6}") int maxAttempts,
                           @Value("${rocketmq.producer.send-message-timeout:3000}") long sendTimeoutMs) {
        this.outbox = outbox;
        this.store = store;
        this.mq = mq;
        this.clock = clock;
        this.maxAttempts = Math.max(1, maxAttempts);
        this.sendTimeoutMs = sendTimeoutMs;
    }

    public void afterCommit(long id) {
        try {
            fastPath.execute(() -> {
                try {
                    outbox.findById(id).ifPresent(this::tryDispatch);
                } catch (RuntimeException e) {
                    log.warn("[Outbox] 快速投递读取失败，交给补投任务 id={}", id, e);
                }
            });
        } catch (RejectedExecutionException e) {
            log.debug("[Outbox] 快速投递队列已满，交给补投任务 id={}", id);
        }
    }

    @PreDestroy
    void stop() {
        fastPath.shutdownNow();
    }

    @Scheduled(fixedDelayString = "${app.workflow.outbox-scan-ms:1000}")
    public void dispatchDue() {
        outbox.findTop50ByStatusAndNextAttemptAtLessThanEqualOrderByNextAttemptAtAscIdAsc(
                PENDING, LocalDateTime.now(clock)).forEach(this::tryDispatch);
    }

    private void tryDispatch(OutboxMessage row) {
        try {
            dispatch(row);
        } catch (RuntimeException e) {
            log.error("[Outbox] 投递状态更新失败，将由租约到期后恢复 id={} taskId={}",
                    row.getId(), row.getTaskId(), e);
        }
    }

    void dispatch(OutboxMessage row) {
        LocalDateTime now = LocalDateTime.now(clock);
        if (row.getStatus() != PENDING || row.getNextAttemptAt().isAfter(now)) {
            return;
        }
        int previous = row.getSendAttempts();
        if (previous >= maxAttempts) {
            store.settleDelivery(row, previous, DEAD, now, "投递租约过期且重试次数已用尽");
            return;
        }
        // Even a process exit during send leaves a due row for another publisher.
        var lease = now.plus(Duration.ofMillis(sendTimeoutMs)).plusSeconds(10);
        if (!store.claimDelivery(row.getId(), previous, now, lease)) {
            return;
        }

        int attempt = previous + 1;
        try {
            var message = new AgentTaskMessage(row.getTaskId(), row.getIntent(), row.getRepoHint(),
                    row.getExpectedTaskAttempt(), clock.millis());
            var response = mq.syncSend(TOPIC, message, sendTimeoutMs);
            if (response == null || response.getSendStatus() != SendStatus.SEND_OK) {
                throw new IllegalStateException("RocketMQ 未确认投递");
            }
        } catch (RuntimeException e) {
            var status = attempt >= maxAttempts ? DEAD : PENDING;
            var due = LocalDateTime.now(clock).plusSeconds(Math.min(300L, 1L << Math.min(attempt, 9)));
            store.settleDelivery(row, attempt, status, due, e.getClass().getSimpleName() + ": " + e.getMessage());
            log.warn("[Outbox] 投递失败 taskId={} attempt={} status={} nextAttemptAt={}",
                    row.getTaskId(), attempt, status, due);
            return;
        }
        store.settleDelivery(row, attempt, SENT, LocalDateTime.now(clock), null);
        log.info("[Outbox] RocketMQ 已确认 taskId={} attempt={}", row.getTaskId(), attempt);
    }
}
