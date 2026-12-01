package cn.hhu.sen.agentsproj.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class AgentTaskMessage {
    private String taskId;
    private String intent;
    private String repoHint;
    private int expectedTaskAttempt;
    private long enqueuedAtMillis;

    public AgentTaskMessage(String taskId, String intent, String repoHint) {
        this(taskId, intent, repoHint, 0, 0);
    }
}
