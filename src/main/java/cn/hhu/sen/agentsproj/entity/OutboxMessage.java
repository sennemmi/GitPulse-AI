package cn.hhu.sen.agentsproj.entity;

import jakarta.persistence.*;
import lombok.Getter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDateTime;

@Getter
@Entity
@Table(name = "outbox_message")
public class OutboxMessage {
    public enum Status { PENDING, SENT, DEAD }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String taskId;
    private String intent;
    private String repoHint;
    private int expectedTaskAttempt;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(length = 16, nullable = false)
    private Status status = Status.PENDING;
    private int sendAttempts;
    private LocalDateTime nextAttemptAt;

    @Column(columnDefinition = "TEXT")
    private String lastError;

    protected OutboxMessage() {
    }

    public OutboxMessage(TaskRecord task, int expectedTaskAttempt, LocalDateTime due) {
        this.taskId = task.getTaskId();
        this.intent = task.getIntent();
        this.repoHint = task.getRepoHint();
        this.expectedTaskAttempt = expectedTaskAttempt;
        this.nextAttemptAt = due;
    }
}
