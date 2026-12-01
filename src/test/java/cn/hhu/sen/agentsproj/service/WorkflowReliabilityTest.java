package cn.hhu.sen.agentsproj.service;

import cn.hhu.sen.agentsproj.controller.AgentController;
import cn.hhu.sen.agentsproj.entity.OutboxMessage.Status;
import cn.hhu.sen.agentsproj.entity.TaskRecord;
import cn.hhu.sen.agentsproj.model.AgentTaskMessage;
import cn.hhu.sen.agentsproj.model.TechReport;
import cn.hhu.sen.agentsproj.support.OfflineWorkflow;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBucket;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WorkflowReliabilityTest {
    @Test
    void outboxInsertFailureRollsBackTaskAndDoesNotRunAfterCommit() {
        try (var flow = new OfflineWorkflow()) {
            when(flow.outbox.save(any())).thenThrow(new DataAccessResourceFailureException("DB write failed"));
            assertThatThrownBy(() -> flow.submit("rollback", "owner/repo"))
                    .isInstanceOf(DataAccessResourceFailureException.class);
            assertThat(flow.tasks.findById("rollback")).isEmpty();
            verify(flow.publisher, never()).afterCommit(anyLong());
            verifyNoInteractions(flow.mq);
        }
    }

    @Test
    void afterCommitCanDeliverWithoutWaitingForTheScanner() throws Exception {
        try (var flow = new OfflineWorkflow()) {
            doCallRealMethod().when(flow.publisher).afterCommit(anyLong());
            var brokerAck = new CountDownLatch(1);
            when(flow.mq.syncSend(anyString(), any(AgentTaskMessage.class), anyLong()))
                    .thenAnswer(call -> {
                        assertThat(flow.task("fast-path").getStatus()).isEqualTo("PENDING");
                        var ack = flow.accept(call.getArgument(1));
                        brokerAck.countDown();
                        return ack;
                    });
            flow.submit("fast-path", "owner/repo");
            assertThat(brokerAck.await(5, TimeUnit.SECONDS)).isTrue();
            flow.deliver();
            assertThat(flow.task("fast-path").getStatus()).isEqualTo("SUCCESS");
        }
    }

    @Test
    void lostBrokerConnectionLeavesDueWorkForCompensation() {
        try (var flow = new OfflineWorkflow()) {
            when(flow.mq.syncSend(anyString(), any(AgentTaskMessage.class), anyLong()))
                    .thenThrow(new IllegalStateException("broker unavailable"))
                    .thenAnswer(call -> flow.accept(call.getArgument(1)));
            flow.submit("recovered", "owner/repo");

            verify(flow.publisher).afterCommit(1L);
            flow.publisher.dispatchDue();
            assertThat(flow.outbox.findById(1L).orElseThrow().getStatus()).isEqualTo(Status.PENDING);
            assertThat(flow.task("recovered").getStatus()).isEqualTo("PENDING");
            flow.publisher.dispatchDue();
            verify(flow.mq, times(1)).syncSend(anyString(), any(AgentTaskMessage.class), anyLong());

            flow.clock.advance(Duration.ofSeconds(2));
            flow.publisher.dispatchDue();
            assertThat(flow.outbox.findById(1L).orElseThrow().getStatus()).isEqualTo(Status.SENT);
            flow.deliver();
            assertThat(flow.task("recovered").getStatus()).isEqualTo("SUCCESS");
            assertThat(flow.task("recovered").getResultData()).contains("Offline report");
            verify(flow.mq, times(2)).syncSend(anyString(), any(AgentTaskMessage.class), anyLong());
        }
    }

    @Test
    void exhaustedOutboxAttemptsSetDeadAndFailTheWaitingTask() {
        try (var flow = new OfflineWorkflow()) {
            when(flow.mq.syncSend(anyString(), any(AgentTaskMessage.class), anyLong()))
                    .thenThrow(new IllegalStateException("broker unavailable"));
            flow.submit("dead", "owner/repo");
            for (int attempt = 1; attempt <= 3; attempt++) {
                flow.publisher.dispatchDue();
                flow.clock.advance(Duration.ofSeconds(1L << attempt));
            }
            flow.publisher.dispatchDue();

            assertThat(flow.outbox.findById(1L).orElseThrow().getStatus()).isEqualTo(Status.DEAD);
            var task = flow.task("dead");
            assertThat(task.getStatus()).isEqualTo("FAILED");
            assertThat(task.getErrorMsg()).startsWith("OUTBOX_DEAD:");
            assertThat(task.getResultData()).isNull();
            verify(flow.mq, times(3)).syncSend(anyString(), any(AgentTaskMessage.class), anyLong());
        }
    }

    @Test
    void concurrentDuplicatesOnlyRunOnceAndListenerWaitsForCommittedResult() throws Exception {
        try (var flow = new OfflineWorkflow(); var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            doAnswer(call -> {
                entered.countDown();
                assertThat(Thread.currentThread().isVirtual()).isTrue();
                assertThat(MDC.get("taskId")).isEqualTo("once");
                assertThat(MDC.get("sessionId")).isEqualTo("once");
                assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                return new TechReport();
            }).when(flow.report).generateTechReport(any());

            flow.submit("once", "owner/repo");
            var message = new AgentTaskMessage("once", null, "wrong/repo");
            var first = callers.submit(() -> flow.consumer.onMessage(message));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                callers.submit(() -> flow.consumer.onMessage(message)).get(5, TimeUnit.SECONDS);
                assertThat(first.isDone()).isFalse();
                assertThat(flow.task("once").getStatus()).isEqualTo("PROCESSING");
                assertThat(flow.task("once").getResultData()).isNull();
            } finally {
                release.countDown();
            }
            first.get(5, TimeUnit.SECONDS);
            flow.consumer.onMessage(message);

            var task = flow.task("once");
            assertThat(task.getStatus()).isEqualTo("SUCCESS");
            assertThat(task.getResultData()).contains("技术分析报告");
            assertThat(task.getErrorMsg()).isNull();
            verify(flow.cache.research).run("owner/repo");
            verify(flow.report).generateTechReport(any());
            verify(flow.tasks).settle(eq("once"), eq(1), eq("SUCCESS"), eq(task.getResultData()), isNull(), any());
        }
    }

    @Test
    void expiredWorkerIsRequeuedAndCannotOverwriteTheNewResult() {
        try (var flow = new OfflineWorkflow()) {
            flow.submit("crash", "owner/repo");
            flow.publisher.dispatchDue();
            var initial = flow.messages.remove();
            assertThat(flow.tasks.claim("crash", 0, flow.now(), flow.now().plusMinutes(2))).isEqualTo(1);
            flow.clock.advance(Duration.ofMinutes(2));
            flow.workflow.recoverExpiredTasks();
            flow.consumer.onMessage(initial);
            assertThat(flow.task("crash").getStatus()).isEqualTo("RETRYING");
            flow.publisher.dispatchDue();
            assertThat(flow.messages.element().getExpectedTaskAttempt()).isEqualTo(1);
            flow.deliver();

            var result = flow.task("crash");
            assertThat(result.getStatus()).isEqualTo("SUCCESS");
            assertThat(result.getExecutionAttempt()).isEqualTo(2);
            assertThat(flow.tasks.settle("crash", 1, "FAILED", null, "stale write", flow.now())).isZero();
            assertThat(flow.task("crash").getResultData()).isEqualTo(result.getResultData());
        }
    }

    @Test
    void aWorkerDelayedBeforeLoadingTheTaskCannotBorrowTheNewWorkersLease() {
        try (var flow = new OfflineWorkflow()) {
            flow.submit("delayed", "owner/repo");
            var newOwner = new TaskRecord();
            newOwner.setTaskId("delayed");
            newOwner.setStatus("PROCESSING");
            newOwner.setExecutionAttempt(2);
            newOwner.setLeaseUntil(flow.now().plusMinutes(1));
            doReturn(Optional.of(newOwner)).when(flow.tasks).findById("delayed");

            flow.consumer.onMessage(new AgentTaskMessage("delayed", null, null));

            verify(flow.tasks).claim(eq("delayed"), eq(0), any(), any());
            verifyNoInteractions(flow.report, flow.cache.research);
            verify(flow.tasks, never()).settle(anyString(), anyInt(), anyString(), any(), any(), any());
        }
    }

    @Test
    void degradedReportSettlesWithBothResultAndReason() {
        try (var flow = new OfflineWorkflow()) {
            var report = new TechReport();
            report.setQuality(TechReport.Quality.DEGRADED);
            report.setDegradationReason("REPORT_PARSE_ERROR");
            doReturn(report).when(flow.report).generateTechReport(any());
            flow.submit("degraded", "owner/repo");
            flow.publisher.dispatchDue();
            flow.deliver();
            var task = flow.task("degraded");
            assertThat(task.getStatus()).isEqualTo("DEGRADED");
            assertThat(task.getResultData()).contains("REPORT_PARSE_ERROR", "未评分");
            assertThat(task.getErrorMsg()).isEqualTo("REPORT_PARSE_ERROR");
            verify(flow.tasks).settle(eq("degraded"), eq(1), eq("DEGRADED"),
                    eq(task.getResultData()), eq(task.getErrorMsg()), any());
        }
    }

    @Test
    void aPersistenceFailureEscapesTheListenerForBrokerRetry() {
        try (var flow = new OfflineWorkflow()) {
            flow.submit("database-failure", "owner/repo");
            flow.publisher.dispatchDue();
            when(flow.tasks.settle(eq("database-failure"), anyInt(), anyString(), anyString(), isNull(), any()))
                    .thenThrow(new DataAccessResourceFailureException("DB unreachable"));
            assertThatThrownBy(flow::deliver).isInstanceOf(IllegalStateException.class)
                    .hasCauseInstanceOf(DataAccessResourceFailureException.class);
            assertThat(flow.task("database-failure").getStatus()).isEqualTo("PROCESSING");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void sameTokenReturnsTheOriginalTaskAfterRedisExpiryAndConcurrentInsertCollision() {
        try (var flow = new OfflineWorkflow()) {
            var controller = new AgentController(flow.workflow, flow.tasks, flow.cache.redis);
            RBucket<String> bucket = mock(RBucket.class);
            when(flow.cache.redis.<String>getBucket("idempotent:token:issued-token")).thenReturn(bucket);
            when(bucket.get()).thenReturn("unused", (String) null);
            var first = controller.chat(new AgentController.ChatRequest("owner/repo"), "issued-token");
            assertThat(first.getStatusCode().value()).isEqualTo(200);
            String originalId = first.getBody().get("taskId");

            var collision = flow.workflow.submitTask(flow.context("collision", "owner/other"), "issued-token");
            assertThat(collision.getTaskId()).isEqualTo(originalId);
            assertThat(flow.tasks.findById("collision")).isEmpty();
            flow.publisher.dispatchDue();
            flow.deliver();
            var retry = controller.chat(new AgentController.ChatRequest("owner/repo"), "issued-token");
            assertThat(retry.getBody()).containsEntry("taskId", originalId).containsEntry("status", "SUCCESS");
            verify(bucket).get();
            verify(flow.outbox).save(any());
        }
    }
}
