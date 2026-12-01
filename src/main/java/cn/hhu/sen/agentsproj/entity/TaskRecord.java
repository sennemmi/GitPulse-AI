package cn.hhu.sen.agentsproj.entity;

import cn.hhu.sen.agentsproj.model.TaskStatus;
import jakarta.persistence.*;
import lombok.Data;
import com.fasterxml.jackson.annotation.JsonIgnore;
import org.springframework.data.domain.Persistable;
import java.time.LocalDateTime;

@Data
@Entity
@Table(name = "task_record")
public class TaskRecord implements Persistable<String> {
    @Id
    private String taskId;
    private String intent;
    private String repoHint;
    private String status;
    @JsonIgnore
    private String idempotencyKey;
    @JsonIgnore
    private int executionAttempt;
    @JsonIgnore
    private LocalDateTime leaseUntil;

    @Column(columnDefinition = "TEXT")
    private String resultData;

    @Column(columnDefinition = "TEXT")
    private String errorMsg;

    @Column(columnDefinition = "TEXT")
    private String userMessage;

    @Column(updatable = false)
    private LocalDateTime createTime;
    private LocalDateTime updateTime;

    @PrePersist
    protected void onCreate() {
        createTime = LocalDateTime.now();
        updateTime = LocalDateTime.now();
    }

    @PreUpdate
    protected void onUpdate() {
        updateTime = LocalDateTime.now();
    }

    public TaskStatus getTaskStatus() {
        return status != null ? TaskStatus.valueOf(status) : null;
    }

    @Override
    @JsonIgnore
    public String getId() {
        return taskId;
    }

    @Override
    @JsonIgnore
    public boolean isNew() {
        return createTime == null;
    }
}
