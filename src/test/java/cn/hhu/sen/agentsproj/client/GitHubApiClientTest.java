package cn.hhu.sen.agentsproj.client;

import cn.hhu.sen.agentsproj.exception.RetryableWorkException;
import cn.hhu.sen.agentsproj.service.DownstreamCalls;
import cn.hhu.sen.agentsproj.support.MutableClock;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

class GitHubApiClientTest {
    @Test
    void consumesRateLimitFeedbackAndDoesNotRetryInTheHttpClient() {
        var calls = new AtomicInteger();
        var clock = new MutableClock();
        var web = WebClient.builder().exchangeFunction(request -> Mono.just(
                calls.incrementAndGet() == 1
                        ? ClientResponse.create(HttpStatus.FORBIDDEN)
                                .header(HttpHeaders.RETRY_AFTER, "90").build()
                        : ClientResponse.create(HttpStatus.OK).body("available").build()));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var timeout = Duration.ofSeconds(5);
            var budget = new DownstreamCalls(executor, 4, 2, 1, timeout, timeout, timeout);
            var github = new GitHubApiClient(web, budget, clock, "", false, "", 0);
            assertThatThrownBy(() -> github.getReadme("owner", "repo"))
                    .isInstanceOfSatisfying(RetryableWorkException.class, failure -> {
                        assertThat(failure.getCode()).isEqualTo("GITHUB_RATE_LIMIT");
                        assertThat(failure.getRetryAfter()).isEqualTo(Duration.ofSeconds(90));
                    });
            clock.advance(Duration.ofSeconds(89));
            assertThatThrownBy(() -> github.getReadme("owner", "other"))
                    .isInstanceOfSatisfying(RetryableWorkException.class, failure ->
                            assertThat(failure.getRetryAfter()).isEqualTo(Duration.ofSeconds(1)));
            assertThat(calls.get()).isEqualTo(1);
            clock.advance(Duration.ofSeconds(1));
            assertThat(github.getReadme("owner", "other")).isEqualTo("available");
            assertThat(calls.get()).isEqualTo(2);
        }
    }
}
