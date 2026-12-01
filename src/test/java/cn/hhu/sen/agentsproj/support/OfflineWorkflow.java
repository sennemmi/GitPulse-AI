package cn.hhu.sen.agentsproj.support;

import cn.hhu.sen.agentsproj.agent.IntentAgent;
import cn.hhu.sen.agentsproj.agent.ReportAgent;
import cn.hhu.sen.agentsproj.entity.OutboxMessage;
import cn.hhu.sen.agentsproj.entity.OutboxMessage.Status;
import cn.hhu.sen.agentsproj.entity.TaskRecord;
import cn.hhu.sen.agentsproj.model.AgentTaskMessage;
import cn.hhu.sen.agentsproj.model.TechReport;
import cn.hhu.sen.agentsproj.model.WorkflowContext;
import cn.hhu.sen.agentsproj.mq.AgentPipelineConsumer;
import cn.hhu.sen.agentsproj.repository.OutboxMessageRepository;
import cn.hhu.sen.agentsproj.repository.TaskRecordRepository;
import cn.hhu.sen.agentsproj.service.*;
import cn.hhu.sen.agentsproj.tools.GitHubTools;
import cn.hhu.sen.agentsproj.tools.ImageTools;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.BeanUtils;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public final class OfflineWorkflow implements AutoCloseable {
    public final MutableClock clock = new MutableClock();
    public final OfflineCache cache = new OfflineCache(clock);
    public final IntentAgent intent = mock(IntentAgent.class);
    public final ReportAgent report = mock(ReportAgent.class);
    public final TaskRecordRepository tasks = mock(TaskRecordRepository.class);
    public final OutboxMessageRepository outbox = mock(OutboxMessageRepository.class);
    public final RocketMQTemplate mq = mock(RocketMQTemplate.class);
    public final ConcurrentLinkedQueue<AgentTaskMessage> messages = new ConcurrentLinkedQueue<>();
    public final GitHubWorkflowService workflow;
    public final AgentPipelineConsumer consumer;
    public final OutboxPublisher publisher;

    private final Map<String, TaskRecord> records = new ConcurrentHashMap<>();
    private final Map<Long, OutboxMessage> deliveries = new ConcurrentHashMap<>();
    private final AtomicLong nextMessage = new AtomicLong();
    private final java.util.concurrent.ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public OfflineWorkflow() {
        stubTasks();
        stubOutbox();
        when(intent.recognizeIntent(anyString())).thenAnswer(call ->
                new IntentAgent.IntentResult("ANALYZE_AND_GENERATE", call.getArgument(0)));
        when(report.generateTechReport(any())).thenAnswer(call -> {
            var analysis = call.<cn.hhu.sen.agentsproj.model.ProjectAnalysis>getArgument(0);
            var result = new TechReport();
            result.setRepoName(analysis.getFullName());
            result.setSummary("Offline report");
            result.setScore(80);
            return result;
        });
        when(mq.syncSend(eq(OutboxPublisher.TOPIC), any(AgentTaskMessage.class), eq(3_000L)))
                .thenAnswer(call -> accept(call.getArgument(1)));

        var store = new WorkflowStore(tasks, outbox, clock);
        publisher = spy(new OutboxPublisher(outbox, store, mq, clock, 3, 3_000L));
        doNothing().when(publisher).afterCommit(anyLong());
        workflow = new GitHubWorkflowService(mock(ChatClient.Builder.class), mock(GitHubTools.class), report,
                mock(ImageTools.class), mock(ReportExportService.class), new ObjectMapper(), intent, tasks, store,
                publisher, cache.service, mock(DownstreamCalls.class), new TestTransactionManager(), clock,
                Duration.ofMinutes(1), 3, false);
        consumer = new AgentPipelineConsumer(workflow, executor, Duration.ofSeconds(10), clock);
    }

    public String submit(String id, String repo) {
        return workflow.submitTask(context(id, repo));
    }

    public WorkflowContext context(String id, String repo) {
        return WorkflowContext.builder().sessionId(id).userMessage(repo).build();
    }

    public TaskRecord task(String id) {
        return tasks.findById(id).orElseThrow();
    }

    public LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    public SendResult accept(AgentTaskMessage message) {
        messages.add(message);
        var result = new SendResult();
        result.setSendStatus(SendStatus.SEND_OK);
        return result;
    }

    public void deliver() {
        AgentTaskMessage message;
        while ((message = messages.poll()) != null) {
            consumer.onMessage(message);
        }
    }

    private void stubTasks() {
        when(tasks.saveAndFlush(any(TaskRecord.class))).thenAnswer(call -> {
            TaskRecord task = call.getArgument(0);
            if (!TransactionSynchronizationManager.isActualTransactionActive()) {
                throw new AssertionError("Task insert must run in the submission transaction");
            }
            synchronized (records) {
                if (task.getIdempotencyKey() != null && records.values().stream().anyMatch(
                        existing -> task.getIdempotencyKey().equals(existing.getIdempotencyKey()))) {
                    throw new DataIntegrityViolationException("duplicate idempotency key");
                }
                task.setCreateTime(now());
                task.setUpdateTime(now());
                records.put(task.getTaskId(), copy(task));
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        if (status == STATUS_ROLLED_BACK) {
                            records.remove(task.getTaskId());
                        }
                    }
                });
                return task;
            }
        });
        when(tasks.findById(anyString())).thenAnswer(call ->
                Optional.ofNullable(records.get(call.getArgument(0))).map(OfflineWorkflow::copy));
        when(tasks.findByIdempotencyKey(anyString())).thenAnswer(call -> records.values().stream()
                .filter(task -> call.<String>getArgument(0).equals(task.getIdempotencyKey()))
                .findFirst().map(OfflineWorkflow::copy));
        when(tasks.claim(anyString(), anyInt(), any(), any())).thenAnswer(call -> {
            synchronized (records) {
                var task = records.get(call.getArgument(0));
                if (!claimable(task, call.getArgument(1))) {
                    return 0;
                }
                task.setStatus("PROCESSING");
                task.setExecutionAttempt(task.getExecutionAttempt() + 1);
                task.setUpdateTime(call.getArgument(2));
                task.setLeaseUntil(call.getArgument(3));
                task.setErrorMsg(null);
                return 1;
            }
        });
        when(tasks.settle(anyString(), anyInt(), anyString(), nullable(String.class),
                nullable(String.class), any())).thenAnswer(call -> {
            synchronized (records) {
                var task = records.get(call.getArgument(0));
                var now = call.<LocalDateTime>getArgument(5);
                if (!processing(task, call.getArgument(1)) || !task.getLeaseUntil().isAfter(now)) {
                    return 0;
                }
                settle(task, call.getArgument(2), call.getArgument(3), call.getArgument(4), now);
                return 1;
            }
        });
        when(tasks.failUndelivered(anyString(), anyInt(), anyString(), any())).thenAnswer(call -> {
            synchronized (records) {
                var task = records.get(call.getArgument(0));
                if (!claimable(task, call.getArgument(1))) {
                    return 0;
                }
                settle(task, "FAILED", null, call.getArgument(2), call.getArgument(3));
                return 1;
            }
        });
        when(tasks.findExpired(any(), any())).thenAnswer(call -> records.values().stream()
                .filter(task -> processing(task, task.getExecutionAttempt())
                        && !task.getLeaseUntil().isAfter(call.getArgument(0)))
                .map(OfflineWorkflow::copy).toList());
        when(tasks.recoverExpired(anyString(), anyInt(), anyString(), anyString(), any())).thenAnswer(call -> {
            synchronized (records) {
                var task = records.get(call.getArgument(0));
                LocalDateTime now = call.getArgument(4);
                if (!processing(task, call.getArgument(1)) || task.getLeaseUntil().isAfter(now)) {
                    return 0;
                }
                settle(task, call.getArgument(2), null, call.getArgument(3), now);
                return 1;
            }
        });
    }

    private void stubOutbox() {
        when(outbox.save(any(OutboxMessage.class))).thenAnswer(call -> {
            OutboxMessage row = call.getArgument(0);
            long id = nextMessage.incrementAndGet();
            ReflectionTestUtils.setField(row, "id", id);
            deliveries.put(id, row);
            return row;
        });
        when(outbox.findById(anyLong())).thenAnswer(call ->
                Optional.ofNullable(deliveries.get(call.getArgument(0))));
        when(outbox.findTop50ByStatusAndNextAttemptAtLessThanEqualOrderByNextAttemptAtAscIdAsc(any(), any()))
                .thenAnswer(call -> deliveries.values().stream().filter(row -> row.getStatus() == call.getArgument(0)
                        && !row.getNextAttemptAt().isAfter(call.getArgument(1)))
                        .sorted(Comparator.comparing(OutboxMessage::getId)).toList());
        when(outbox.claim(anyLong(), any(), anyInt(), any(), any())).thenAnswer(call -> {
            synchronized (deliveries) {
                var row = deliveries.get(call.getArgument(0));
                if (row.getStatus() != call.<Status>getArgument(1) || row.getSendAttempts() != call.<Integer>getArgument(2)
                        || row.getNextAttemptAt().isAfter(call.getArgument(3))) {
                    return 0;
                }
                ReflectionTestUtils.setField(row, "sendAttempts", row.getSendAttempts() + 1);
                ReflectionTestUtils.setField(row, "nextAttemptAt", call.getArgument(4));
                return 1;
            }
        });
        when(outbox.settle(anyLong(), any(), anyInt(), any(), any(), nullable(String.class))).thenAnswer(call -> {
            synchronized (deliveries) {
                var row = deliveries.get(call.getArgument(0));
                if (row.getStatus() != call.<Status>getArgument(1) || row.getSendAttempts() != call.<Integer>getArgument(2)) {
                    return 0;
                }
                ReflectionTestUtils.setField(row, "status", call.getArgument(3));
                ReflectionTestUtils.setField(row, "nextAttemptAt", call.getArgument(4));
                ReflectionTestUtils.setField(row, "lastError", call.getArgument(5));
                return 1;
            }
        });
    }

    private static boolean claimable(TaskRecord task, int attempt) {
        return task != null && task.getExecutionAttempt() == attempt
                && ("PENDING".equals(task.getStatus()) || "RETRYING".equals(task.getStatus()));
    }

    private static boolean processing(TaskRecord task, int attempt) {
        return task != null && task.getExecutionAttempt() == attempt && "PROCESSING".equals(task.getStatus());
    }

    private static TaskRecord copy(TaskRecord task) {
        var snapshot = new TaskRecord();
        BeanUtils.copyProperties(task, snapshot);
        return snapshot;
    }

    private static void settle(TaskRecord task, String status, String result, String error, LocalDateTime now) {
        task.setStatus(status);
        task.setResultData(result);
        task.setErrorMsg(error);
        task.setUpdateTime(now);
        task.setLeaseUntil(null);
    }

    @Override
    public void close() {
        ReflectionTestUtils.invokeMethod(publisher, "stop");
        executor.close();
    }

    private static final class TestTransactionManager extends AbstractPlatformTransactionManager {
        @Override
        protected Object doGetTransaction() { return new Object(); }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {}

        @Override
        protected void doCommit(DefaultTransactionStatus status) {}

        @Override
        protected void doRollback(DefaultTransactionStatus status) {}
    }
}
