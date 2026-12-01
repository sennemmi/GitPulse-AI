package cn.hhu.sen.agentsproj.service;

import cn.hhu.sen.agentsproj.entity.OutboxMessage;
import cn.hhu.sen.agentsproj.entity.OutboxMessage.Status;
import cn.hhu.sen.agentsproj.entity.TaskRecord;
import cn.hhu.sen.agentsproj.model.TaskStatus;
import cn.hhu.sen.agentsproj.repository.OutboxMessageRepository;
import cn.hhu.sen.agentsproj.repository.TaskRecordRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;

@Service
public class WorkflowStore {
    private final TaskRecordRepository tasks;
    private final OutboxMessageRepository outbox;
    private final Clock clock;

    public WorkflowStore(TaskRecordRepository tasks, OutboxMessageRepository outbox, Clock clock) {
        this.tasks = tasks;
        this.outbox = outbox;
        this.clock = clock;
    }

    // The caller owns the submission transaction and registers the after-commit notification.
    @Transactional
    public OutboxMessage create(TaskRecord task) {
        tasks.saveAndFlush(task);
        return outbox.save(new OutboxMessage(task, 0, LocalDateTime.now(clock)));
    }

    @Transactional
    public boolean claimDelivery(long id, int previous, LocalDateTime now, LocalDateTime lease) {
        return outbox.claim(id, Status.PENDING, previous, now, lease) == 1;
    }

    @Transactional
    public void settleDelivery(OutboxMessage row, int attempt, Status status, LocalDateTime due, String error) {
        int changed = outbox.settle(row.getId(), Status.PENDING, attempt, status, due, error);
        if (changed == 1 && status == Status.DEAD) {
            tasks.failUndelivered(row.getTaskId(), row.getExpectedTaskAttempt(),
                    "OUTBOX_DEAD: " + error, LocalDateTime.now(clock));
        }
    }

    @Transactional
    public boolean retry(TaskRecord task, LocalDateTime due, String error, boolean expired) {
        var now = LocalDateTime.now(clock);
        int changed = expired
                ? tasks.recoverExpired(task.getTaskId(), task.getExecutionAttempt(), "RETRYING", error, now)
                : tasks.settle(task.getTaskId(), task.getExecutionAttempt(), "RETRYING", null, error, now);
        if (changed == 0) {
            return false;
        }
        outbox.save(new OutboxMessage(task, task.getExecutionAttempt(), due));
        return true;
    }

    @Transactional
    public boolean recoverFailed(TaskRecord task, String error) {
        return tasks.recoverExpired(task.getTaskId(), task.getExecutionAttempt(),
                TaskStatus.FAILED.name(), error, LocalDateTime.now(clock)) == 1;
    }
}
