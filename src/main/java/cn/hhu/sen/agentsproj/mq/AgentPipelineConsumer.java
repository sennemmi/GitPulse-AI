package cn.hhu.sen.agentsproj.mq;

import cn.hhu.sen.agentsproj.config.TaskMdc;
import cn.hhu.sen.agentsproj.model.AgentTaskMessage;
import cn.hhu.sen.agentsproj.service.GitHubWorkflowService;
import cn.hhu.sen.agentsproj.service.OutboxPublisher;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
@Slf4j
@RocketMQMessageListener(topic = OutboxPublisher.TOPIC, consumerGroup = "agent-pipeline-consumer-group",
        consumeThreadNumber = 8, consumeThreadMax = 8, consumeTimeout = 30)
public class AgentPipelineConsumer implements RocketMQListener<AgentTaskMessage> {

    private final GitHubWorkflowService workflowService;
    private final ExecutorService virtualThreadExecutor;
    private final Duration taskTimeout;
    private final Clock clock;

    public AgentPipelineConsumer(GitHubWorkflowService workflowService,
                                 @Qualifier("virtualThreadExecutor") ExecutorService virtualThreadExecutor,
                                 @Value("${app.workflow.task-timeout:25m}") Duration taskTimeout, Clock clock) {
        this.workflowService = workflowService;
        this.virtualThreadExecutor = virtualThreadExecutor;
        this.taskTimeout = taskTimeout;
        this.clock = clock;
    }

    @Override
    public void onMessage(AgentTaskMessage message) {
        var context = new HashMap<String, String>();
        var inheritedContext = MDC.getCopyOfContextMap();
        if (inheritedContext != null) {
            context.putAll(inheritedContext);
        }
        context.put("sessionId", message.getTaskId());
        context.put("taskId", message.getTaskId());
        var future = virtualThreadExecutor.submit(() -> TaskMdc.withContext(context, () -> {
            if (message.getEnqueuedAtMillis() > 0) {
                log.info("[Consumer] brokerQueueMs={}", Math.max(0, clock.millis() - message.getEnqueuedAtMillis()));
            }
            workflowService.processTask(message.getTaskId(), message.getExpectedTaskAttempt());
            return null;
        }));
        try {
            // ACK after a terminal write, a durable retry, or a losing conditional claim.
            future.get(taskTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("消费者等待任务时被中断", e);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new IllegalStateException("消费者等待任务超时", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("任务状态未能确认，交由 RocketMQ 重试", e.getCause());
        }
    }
}
