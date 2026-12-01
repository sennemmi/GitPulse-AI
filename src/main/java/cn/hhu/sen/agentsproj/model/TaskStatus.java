package cn.hhu.sen.agentsproj.model;

public enum TaskStatus {
    PENDING,
    RETRYING,
    PROCESSING,
    // Historical values retained for records written before PROCESSING was introduced.
    INTENT_RECOGNIZED,
    DATA_FETCHING,
    AI_ANALYZING,
    REPORT_GENERATING,
    SUCCESS,
    FAILED,
    DEGRADED;

    public boolean isTerminal() {
        return this == SUCCESS || this == FAILED || this == DEGRADED;
    }
}
