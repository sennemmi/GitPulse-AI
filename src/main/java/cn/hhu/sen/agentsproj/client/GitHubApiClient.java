package cn.hhu.sen.agentsproj.client;

import java.time.Duration;
import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import io.netty.channel.ChannelOption;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import cn.hhu.sen.agentsproj.exception.GitHubApiException;
import cn.hhu.sen.agentsproj.exception.NonRetryableException;
import cn.hhu.sen.agentsproj.exception.RetryableWorkException;
import cn.hhu.sen.agentsproj.service.DownstreamCalls;
import lombok.extern.slf4j.Slf4j;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.LoopResources;
import reactor.netty.transport.ProxyProvider;

@Slf4j
@Component
public class GitHubApiClient {

    private final WebClient webClient;
    private final DownstreamCalls downstream;
    private final Clock clock;
    private final AtomicReference<Instant> limitedUntil = new AtomicReference<>(Instant.MIN);

    public GitHubApiClient(WebClient.Builder builder, DownstreamCalls downstream, Clock clock,
                           @Value("${github.token:}") String token,
                           @Value("${proxy.enabled:false}") boolean proxyEnabled,
                           @Value("${proxy.host:}") String proxyHost,
                           @Value("${proxy.port:0}") int proxyPort) {

        this.downstream = downstream;
        this.clock = clock;
        WebClient.Builder webClientBuilder = builder
                .baseUrl("https://api.github.com")
                .defaultHeader("Authorization", token.isEmpty() ? "" : "Bearer " + token)
                .defaultHeader("User-Agent", "GitPulse-AI")
                .defaultHeader("Accept", "application/vnd.github.v3+json");

        HttpClient httpClient;
        if (proxyEnabled && !proxyHost.isEmpty() && proxyPort > 0) {
            log.info("[GitHubApiClient] 启用代理 | {}:{}", proxyHost, proxyPort);
            httpClient = HttpClient.create()
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10000)
                    .responseTimeout(Duration.ofSeconds(30))
                    .runOn(LoopResources.create("github-http", 4, true))
                    .proxy(proxy -> proxy
                            .type(ProxyProvider.Proxy.HTTP)
                            .host(proxyHost)
                            .port(proxyPort));
        } else {
            log.info("[GitHubApiClient] 未启用代理");
            httpClient = HttpClient.create()
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10000)
                    .responseTimeout(Duration.ofSeconds(30))
                    .runOn(LoopResources.create("github-http", 4, true));
        }
        webClientBuilder.clientConnector(new ReactorClientHttpConnector(httpClient));

        this.webClient = webClientBuilder.build();
    }

    public String getReadme(String owner, String repo) {
        log.debug("[GitHubApiClient] 获取 README: {}/{}", owner, repo);
        try {
            String readme = request(() -> webClient.get()
                    .uri("/repos/{owner}/{repo}/readme", owner, repo)
                    .header("Accept", "application/vnd.github.v3.raw")
                    .retrieve()
                    .bodyToMono(String.class)
                    .block());
            log.debug("[GitHubApiClient] 成功获取 README: {}/{} | 长度: {} 字符",
                    owner, repo, readme != null ? readme.length() : 0);
            return readme;
        } catch (WebClientResponseException.NotFound e) {
            log.warn("[GitHubApiClient] 仓库没有 README: {}/{}", owner, repo);
            return "";
        } catch (WebClientRequestException e) {
            throw GitHubApiException.apiError("获取 README 网络请求失败", e);
        } catch (WebClientResponseException e) {
            throw GitHubApiException.apiError("获取 README 失败: " + e.getStatusCode(), e);
        }
    }

    public String getFileTree(String owner, String repo) {
        log.debug("[GitHubApiClient] 获取文件树: {}/{}", owner, repo);
        try {
            String fileTree = request(() -> webClient.get()
                    .uri("/repos/{owner}/{repo}/contents", owner, repo)
                    .retrieve()
                    .bodyToMono(String.class)
                    .block());
            log.debug("[GitHubApiClient] 成功获取文件树: {}/{} | 长度: {} 字符",
                    owner, repo, fileTree != null ? fileTree.length() : 0);
            return fileTree;
        } catch (WebClientResponseException.NotFound e) {
            throw NonRetryableException.githubNotFound(owner + "/" + repo);
        } catch (WebClientRequestException e) {
            throw GitHubApiException.apiError("获取文件树网络请求失败", e);
        } catch (WebClientResponseException e) {
            throw GitHubApiException.apiError("获取文件树失败: " + e.getStatusCode(), e);
        }
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> getRepoMeta(String owner, String repo) {
        log.debug("[GitHubApiClient] 获取仓库元信息: {}/{}", owner, repo);
        try {
            Map<String, Object> meta = request(() -> webClient.get()
                    .uri("/repos/{owner}/{repo}", owner, repo)
                    .retrieve()
                    .bodyToMono(Map.class)
                    .block());
            log.debug("[GitHubApiClient] 成功获取仓库元信息: {}/{}", owner, repo);
            return meta;
        } catch (WebClientResponseException.NotFound e) {
            throw NonRetryableException.githubNotFound(owner + "/" + repo);
        } catch (WebClientRequestException e) {
            throw GitHubApiException.apiError("获取仓库元信息网络请求失败", e);
        } catch (WebClientResponseException e) {
            throw GitHubApiException.apiError("获取仓库元信息失败: " + e.getStatusCode(), e);
        }
    }

    public int getContributorCount(String owner, String repo) {
        log.debug("[GitHubApiClient] 获取贡献者数量: {}/{}", owner, repo);
        try {
            ResponseEntity<Object[]> response = request(() -> webClient.get()
                    .uri("/repos/{owner}/{repo}/contributors?per_page=1&anon=true", owner, repo)
                    .retrieve()
                    .toEntity(Object[].class)
                    .block());
            int count = contributorCount(response);
            log.debug("[GitHubApiClient] 成功获取贡献者数量: {}/{} | count: {}", owner, repo, count);
            return count;
        } catch (WebClientResponseException.NotFound e) {
            throw NonRetryableException.githubNotFound(owner + "/" + repo);
        } catch (WebClientResponseException.Forbidden e) {
            log.warn("[GitHubApiClient] 贡献者接口被限制(仓库过大): {}/{}, 降级返回 -1", owner, repo);
            return -1;
        } catch (WebClientRequestException e) {
            throw GitHubApiException.apiError("获取贡献者数量网络请求失败", e);
        } catch (WebClientResponseException e) {
            throw GitHubApiException.apiError("获取贡献者数量失败: " + e.getStatusCode(), e);
        }
    }

    public String getLatestCommitSha(String owner, String repo) {
        log.debug("[GitHubApiClient] 获取最近 commit: {}/{}", owner, repo);
        try {
            JsonNode commits = request(() -> webClient.get()
                    .uri("/repos/{owner}/{repo}/commits?per_page=1", owner, repo)
                    .retrieve()
                    .bodyToMono(JsonNode.class)
                    .block());
            if (commits != null && commits.isArray() && !commits.isEmpty()) {
                JsonNode sha = commits.get(0).get("sha");
                return sha == null ? "" : sha.asText("");
            }
            return "";
        } catch (WebClientResponseException.NotFound e) {
            throw NonRetryableException.githubNotFound(owner + "/" + repo);
        } catch (WebClientRequestException e) {
            throw GitHubApiException.apiError("获取最近 commit 网络请求失败", e);
        } catch (WebClientResponseException e) {
            throw GitHubApiException.apiError("获取最近 commit 失败: " + e.getStatusCode(), e);
        }
    }

    private <T> T request(Supplier<T> request) {
        return downstream.call(DownstreamCalls.Kind.GITHUB, () -> {
            var remaining = Duration.between(clock.instant(), limitedUntil.get());
            if (remaining.isPositive()) {
                throw new RetryableWorkException("GITHUB_RATE_LIMIT", "GitHub 限流等待中", remaining, null);
            }
            try {
                return request.get();
            } catch (WebClientResponseException e) {
                HttpHeaders headers = e.getHeaders();
                boolean exhausted = "0".equals(headers.getFirst("X-RateLimit-Remaining"));
                int status = e.getStatusCode().value();
                if (status == 429 || (status == 403 && (exhausted || headers.containsKey(HttpHeaders.RETRY_AFTER)
                        || e.getResponseBodyAsString().contains("secondary rate limit")))) {
                    Instant now = clock.instant();
                    Duration delay = retryAfter(headers, now);
                    limitedUntil.accumulateAndGet(now.plus(delay), (a, b) -> a.isAfter(b) ? a : b);
                    throw new RetryableWorkException("GITHUB_RATE_LIMIT", "GitHub API 限流", delay, e);
                }
                if (e.getStatusCode().is5xxServerError()) {
                    throw new RetryableWorkException("GITHUB_UPSTREAM", "GitHub API 返回 " + status, Duration.ZERO, e);
                }
                throw e;
            }
        });
    }

    static Duration retryAfter(HttpHeaders headers, Instant now) {
        String retryAfter = headers.getFirst(HttpHeaders.RETRY_AFTER);
        if (retryAfter != null) {
            try {
                return Duration.ofSeconds(Math.max(1, Long.parseLong(retryAfter)));
            } catch (NumberFormatException e) {
                try {
                    Instant date = java.time.ZonedDateTime.parse(retryAfter,
                            java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                    return date.isAfter(now) ? Duration.between(now, date) : Duration.ofSeconds(1);
                } catch (java.time.format.DateTimeParseException ignored) {
                    // Fall through to the rate-limit reset header.
                }
            }
        }
        if ("0".equals(headers.getFirst("X-RateLimit-Remaining"))) {
            try {
                Instant reset = Instant.ofEpochSecond(Long.parseLong(headers.getFirst("X-RateLimit-Reset")));
                return reset.isAfter(now) ? Duration.between(now, reset) : Duration.ofSeconds(1);
            } catch (NumberFormatException | java.time.DateTimeException ignored) {
                // Fall back to GitHub's recommended one-minute minimum.
            }
        }
        return Duration.ofMinutes(1);
    }

    private int contributorCount(ResponseEntity<Object[]> response) {
        if (response == null) {
            return 0;
        }
        String link = response.getHeaders().getFirst("Link");
        if (link != null) {
            Matcher matcher = Pattern.compile("[?&]page=(\\d+)>; rel=\"last\"").matcher(link);
            if (matcher.find()) {
                return Integer.parseInt(matcher.group(1));
            }
        }
        Object[] body = response.getBody();
        return body == null ? 0 : body.length;
    }
}
