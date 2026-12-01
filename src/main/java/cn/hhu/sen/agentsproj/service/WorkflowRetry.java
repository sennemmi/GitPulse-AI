package cn.hhu.sen.agentsproj.service;

import cn.hhu.sen.agentsproj.exception.BusinessException;
import cn.hhu.sen.agentsproj.exception.NonRetryableException;
import cn.hhu.sen.agentsproj.exception.RetryableWorkException;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.reactive.function.client.WebClientRequestException;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeoutException;

final class WorkflowRetry {
    private WorkflowRetry() {
    }

    static Optional<Duration> delay(Throwable error, int attempt) {
        var backoff = Duration.ofSeconds(Math.min(60, 1L << Math.min(attempt, 6)));
        for (var cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof NonRetryableException) {
                return Optional.empty();
            }
            if (cause instanceof RetryableWorkException retry) {
                return Optional.of(retry.getRetryAfter().compareTo(backoff) > 0 ? retry.getRetryAfter() : backoff);
            }
            if (cause instanceof BusinessException business) {
                return switch (business.getErrorCode()) {
                    case AI_SERVICE_ERROR, AI_TIMEOUT, GITHUB_TIMEOUT, IMAGE_GENERATION_TIMEOUT -> Optional.of(backoff);
                    case GITHUB_RATE_LIMIT -> Optional.of(Duration.ofMinutes(1));
                    case GITHUB_API_ERROR -> business.getCause() instanceof WebClientRequestException
                            ? Optional.of(backoff) : Optional.empty();
                    default -> Optional.empty();
                };
            }
            if (cause instanceof TransientAiException || cause instanceof TimeoutException
                    || cause instanceof SocketTimeoutException || cause instanceof ConnectException
                    || cause instanceof ResourceAccessException || cause instanceof WebClientRequestException) {
                return Optional.of(backoff);
            }
        }
        return Optional.empty();
    }

    static String describe(Throwable error) {
        for (var cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof NonRetryableException nonRetryable) {
                return nonRetryable.getErrorCode() + ": " + cause.getMessage();
            }
            if (cause instanceof RetryableWorkException retry) {
                return retry.getCode() + ": " + cause.getMessage();
            }
            if (cause instanceof BusinessException business) {
                return business.getErrorCode().getCode() + ": " + cause.getMessage();
            }
        }
        return error.getClass().getSimpleName() + ": " + error.getMessage();
    }
}
