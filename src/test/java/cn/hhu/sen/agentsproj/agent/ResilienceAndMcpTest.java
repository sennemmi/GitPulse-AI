package cn.hhu.sen.agentsproj.agent;

import cn.hhu.sen.agentsproj.client.GitHubApiClient;
import cn.hhu.sen.agentsproj.config.SentinelConfig;
import cn.hhu.sen.agentsproj.config.VirtualThreadConfig;
import cn.hhu.sen.agentsproj.exception.RetryableWorkException;
import cn.hhu.sen.agentsproj.model.TechReport;
import cn.hhu.sen.agentsproj.service.DownstreamCalls;
import cn.hhu.sen.agentsproj.support.MutableClock;
import cn.hhu.sen.agentsproj.support.OfflineCache;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.mcp.SyncMcpToolCallback;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class ResilienceAndMcpTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String VALID_REPORT = """
            {"summary":"Search infrastructure","maturity":"Beta","techStack":["Java"],
             "coreValue":"Durable search","riskPoints":["Capacity"],"adoptionAdvice":"Trial integration","score":82}
            """;

    @Test
    void springBootBindsDownstreamDurationDefaultsWithoutStartingMiddleware() {
        try (var context = new SpringApplicationBuilder(VirtualThreadConfig.class, DownstreamCalls.class)
                .web(WebApplicationType.NONE).run("--spring.main.banner-mode=off")) {
            assertThat(context.getBean(DownstreamCalls.class).call(DownstreamCalls.Kind.GITHUB,
                    () -> Thread.currentThread().isVirtual())).isTrue();
        }
    }

    @Test
    void sentinelCountsFiveRealResearchFailuresAndBlocksTheSixthInvocation() {
        var previousDegradeRules = DegradeRuleManager.getRules();
        var previousFlowRules = FlowRuleManager.getRules();
        new SentinelConfig().initRules();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var builder = mock(ChatClient.Builder.class);
            var client = mock(ChatClient.class);
            when(builder.build()).thenReturn(client);
            when(client.prompt()).thenThrow(new TransientAiException("provider temporarily unavailable"));
            var github = mock(GitHubApiClient.class);
            when(github.getReadme("owner", "repo")).thenReturn("# Readme");
            when(github.getFileTree("owner", "repo")).thenReturn("[]");
            when(github.getRepoMeta("owner", "repo")).thenReturn(Map.of("language", "Java"));
            var research = new ResearchAgent(builder, github, MAPPER, downstream(executor, Duration.ofSeconds(2)), false);

            for (int i = 0; i < 5; i++) {
                assertThatThrownBy(() -> research.run("owner/repo")).isInstanceOf(TransientAiException.class);
            }
            assertThatThrownBy(() -> research.run("owner/repo")).isInstanceOfSatisfying(RetryableWorkException.class,
                    failure -> assertThat(failure.getCode()).isEqualTo("LLM_CIRCUIT_OPEN"));
            verify(client, times(5)).prompt();
            System.out.println("离线 Sentinel 异常=5，第 6 次调用被熔断拦截");
        } finally {
            DegradeRuleManager.loadRules(previousDegradeRules);
            FlowRuleManager.loadRules(previousFlowRules);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void reportUsesOnlyTheAllowedSearchOnceAndPreservesVerifiedEvidence() throws Exception {
        var provider = mock(ObjectProvider.class);
        var registry = mock(SyncMcpToolCallbackProvider.class);
        var disallowed = mock(SyncMcpToolCallback.class);
        var search = mock(SyncMcpToolCallback.class);
        when(provider.getIfAvailable()).thenReturn(registry);
        when(registry.getToolCallbacks()).thenReturn(new ToolCallback[]{disallowed, search});
        when(disallowed.getOriginalToolName()).thenReturn("get_file_contents");
        when(search.getOriginalToolName()).thenReturn("search_repositories");
        String result = """
                {"items":[
                  {"full_name":"owner/repo","html_url":"https://github.com/owner/repo"},
                  {"full_name":"other/lookalike","html_url":"https://example.org/other/lookalike"},
                  {"full_name":"other/private","html_url":"https://github.com/other/private","private":true},
                  {"full_name":"other/search","html_url":"https://github.com/other/search","stargazers_count":12}
                ]}
                """;
        when(search.call(anyString())).thenReturn(MAPPER.writeValueAsString(List.of(Map.of("type", "text", "text", result))));
        var clock = new MutableClock();

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var calls = downstream(executor, Duration.ofSeconds(2));
            var agent = new ReportAgent(chatReturning(VALID_REPORT), MAPPER,
                    new GitHubCompetitorSearch(provider, calls, MAPPER, clock), calls, clock, false);
            var analysis = OfflineCache.analysis("owner/repo");
            analysis.setTags(List.of("search", "ignored"));
            var report = agent.generateTechReport(analysis);

            assertThat(report.getQuality()).isEqualTo(TechReport.Quality.COMPLETE);
            assertThat(report.getCompetitorEvidence()).containsExactly(
                    new TechReport.CompetitorEvidence("other/search", "https://github.com/other/search", clock.instant(), 12L));
            assertThat(report.getCompetitorComparison()).contains("https://github.com/other/search", clock.instant().toString());
            verify(search).call(argThat(args -> args.contains("\"perPage\":5") && args.contains("in:name,description")));
            verify(disallowed, never()).call(anyString());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void reportMarksMalformedOutputAndInvalidScoresAsDegraded() {
        var provider = mock(ObjectProvider.class);
        var clock = new MutableClock();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var calls = downstream(executor, Duration.ofSeconds(2));
            var search = new GitHubCompetitorSearch(provider, calls, MAPPER, clock);
            for (String output : List.of("this is not JSON", VALID_REPORT.replace("82", "101"),
                    VALID_REPORT.replace("82", "\"82\""))) {
                var agent = new ReportAgent(chatReturning(output), MAPPER, search, calls, clock, false);
                var report = agent.generateTechReport(OfflineCache.analysis("owner/repo"));
                assertThat(report.getQuality()).isEqualTo(TechReport.Quality.DEGRADED);
                assertThat(report.getDegradationReason()).startsWith("REPORT_");
                assertThat(report.getScore()).isNull();
                assertThat(report.getSummary()).isEqualTo("Offline analysis for owner/repo");
            }
            var incomplete = new ReportAgent(chatReturning(VALID_REPORT.replace("[\"Capacity\"]", "[]")),
                    MAPPER, search, calls, clock, false).generateTechReport(OfflineCache.analysis("owner/repo"));
            assertThat(incomplete.getQuality()).isEqualTo(TechReport.Quality.PARTIAL);
            assertThat(incomplete.getScore()).isEqualTo(82);
        }
    }

    @Test
    void downstreamConcurrencyRejectsExcessWorkAndTimeoutInterruptsTheOperation() throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var started = new CountDownLatch(1);
            var interrupted = new CountDownLatch(1);
            var calls = downstream(executor, Duration.ofSeconds(2));
            var first = executor.submit(() -> calls.call(DownstreamCalls.Kind.MCP, () -> {
                started.countDown();
                try {
                    Thread.sleep(Duration.ofMinutes(1));
                    return "unexpected";
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    interrupted.countDown();
                    return "cancelled";
                }
            }));

            assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> calls.call(DownstreamCalls.Kind.MCP, () -> "unexpected"))
                    .isInstanceOfSatisfying(RetryableWorkException.class,
                            failure -> assertThat(failure.getCode()).isEqualTo("MCP_BUSY"));
            assertThatThrownBy(() -> first.get(4, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(RetryableWorkException.class)
                    .hasRootCauseInstanceOf(java.util.concurrent.TimeoutException.class);
            assertThat(interrupted.await(1, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void explicitGitHubUrlUsesTheDeterministicRoute() {
        var builder = mock(ChatClient.Builder.class);
        var calls = mock(DownstreamCalls.class);
        var intent = new IntentAgent(builder, MAPPER, calls, false);
        assertThat(intent.recognizeIntent("只分析 https://github.com/OWNER/Repo.git，不生成报告"))
                .isEqualTo(new IntentAgent.IntentResult("ANALYZE_ONLY", "OWNER/Repo"));
        verifyNoInteractions(calls);
    }

    private DownstreamCalls downstream(java.util.concurrent.ExecutorService executor, Duration mcpTimeout) {
        return new DownstreamCalls(executor, 4, 2, 1, Duration.ofSeconds(2), Duration.ofSeconds(3), mcpTimeout);
    }

    private ChatClient.Builder chatReturning(String output) {
        var builder = mock(ChatClient.Builder.class);
        var client = mock(ChatClient.class);
        var request = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
        var call = mock(ChatClient.CallResponseSpec.class);
        when(builder.build()).thenReturn(client);
        when(client.prompt()).thenReturn(request);
        when(request.call()).thenReturn(call);
        when(call.content()).thenReturn(output);
        return builder;
    }
}
