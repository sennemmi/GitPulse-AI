package cn.hhu.sen.agentsproj.exception;

import lombok.Getter;

import java.time.Duration;

@Getter
public class RetryableWorkException extends RuntimeException {
    private final String code;
    private final Duration retryAfter;

    public RetryableWorkException(String code, String message, Duration retryAfter, Throwable cause) {
        super(message, cause);
        this.code = code;
        this.retryAfter = retryAfter;
    }
}
