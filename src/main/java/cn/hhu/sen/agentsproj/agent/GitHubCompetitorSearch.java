package cn.hhu.sen.agentsproj.agent;

import cn.hhu.sen.agentsproj.model.ProjectAnalysis;
import cn.hhu.sen.agentsproj.model.TechReport.CompetitorEvidence;
import cn.hhu.sen.agentsproj.service.DownstreamCalls;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.mcp.SyncMcpToolCallback;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

@Slf4j
@Component
public class GitHubCompetitorSearch {
    private static final String TOOL = "search_repositories";
    private static final int MAX_RESULTS = 5;

    record SearchResult(List<CompetitorEvidence> evidence, String note, boolean incomplete) {}

    private final ObjectProvider<SyncMcpToolCallbackProvider> provider;
    private final DownstreamCalls downstream;
    private final ObjectMapper mapper;
    private final Clock clock;

    public GitHubCompetitorSearch(ObjectProvider<SyncMcpToolCallbackProvider> provider, DownstreamCalls downstream,
                                 ObjectMapper mapper, Clock clock) {
        this.provider = provider;
        this.downstream = downstream;
        this.mapper = mapper;
        this.clock = clock;
    }

    SearchResult search(ProjectAnalysis analysis) {
        try {
            var tools = provider.getIfAvailable();
            if (tools == null) {
                return new SearchResult(List.of(), "未启用 GitHub MCP 搜索", false);
            }
            return downstream.call(DownstreamCalls.Kind.MCP, () -> searchOnce(tools, analysis));
        } catch (RuntimeException e) {
            if (Thread.currentThread().isInterrupted()) {
                throw e;
            }
            log.warn("[MCP] tool={} repo={} outcome=failed error={}", TOOL, analysis.getFullName(),
                    e.getClass().getSimpleName());
            return new SearchResult(List.of(), "MCP_SEARCH_FAILED: 竞品搜索失败或超时", true);
        }
    }

    private SearchResult searchOnce(SyncMcpToolCallbackProvider provider, ProjectAnalysis analysis) {
        var callback = Arrays.stream(provider.getToolCallbacks()).filter(this::allowed).findFirst();
        if (callback.isEmpty()) {
            log.warn("[MCP] tool={} repo={} outcome=unavailable calls=0", TOOL, analysis.getFullName());
            return new SearchResult(List.of(), "MCP_TOOL_UNAVAILABLE: 搜索工具不可用", true);
        }
        String keyword = keyword(analysis);
        try {
            var arguments = mapper.writeValueAsString(Map.of("query", keyword + " in:name,description is:public",
                    "perPage", MAX_RESULTS, "minimal_output", false));
            log.info("[MCP] tool={} repo={} call=1 budget=1", TOOL, analysis.getFullName());
            String response = callback.get().call(arguments);
            var result = parseResult(response, analysis.getFullName());
            log.info("[MCP] tool={} repo={} evidenceCount={} incomplete={}",
                    TOOL, analysis.getFullName(), result.evidence().size(), result.incomplete());
            return result;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("MCP 搜索响应无效", e);
        }
    }

    private boolean allowed(ToolCallback callback) {
        String name = callback instanceof SyncMcpToolCallback mcp
                ? mcp.getOriginalToolName() : callback.getToolDefinition().name();
        return TOOL.equals(name);
    }

    private String keyword(ProjectAnalysis analysis) {
        if (analysis.getTags() != null) {
            var tag = analysis.getTags().stream().filter(Objects::nonNull)
                    .map(String::strip).filter(value -> value.matches("[a-zA-Z0-9][a-zA-Z0-9.+# -]{0,39}"))
                    .findFirst();
            if (tag.isPresent()) {
                return "\"" + tag.get() + "\"";
            }
        }
        String repo = analysis.getFullName();
        return "\"" + repo.substring(repo.lastIndexOf('/') + 1).replaceAll("[^a-zA-Z0-9_.-]", "") + "\"";
    }

    private SearchResult parseResult(String response, String target) throws JsonProcessingException {
        if (response == null || response.length() > 262_144) {
            return new SearchResult(List.of(), "MCP_INVALID_RESPONSE: 搜索响应为空或超出大小限制", true);
        }
        JsonNode result = mapper.readTree(response);
        // Spring AI's sync MCP callback serializes the MCP list of content blocks.
        if (result.isArray() && result.path(0).path("text").isTextual()) {
            result = mapper.readTree(result.path(0).path("text").asText());
        }
        JsonNode items = result.isArray() ? result : result.path("items");
        if (!items.isArray()) {
            items = result.path("repositories");
        }
        var captured = clock.instant();
        var evidence = new LinkedHashMap<String, CompetitorEvidence>();
        for (JsonNode item : items) {
            String name = item.path("full_name").asText();
            String url = item.path("html_url").asText();
            if (!name.matches("[a-zA-Z0-9-]{1,39}/[a-zA-Z0-9_.-]{1,100}") || name.equalsIgnoreCase(target)
                    || !url.equalsIgnoreCase("https://github.com/" + name) || item.path("private").asBoolean()) {
                continue;
            }
            JsonNode stars = item.path("stargazers_count");
            Long starCount = stars.isIntegralNumber() && stars.canConvertToLong() && stars.asLong() >= 0
                    ? stars.asLong() : null;
            evidence.putIfAbsent(name.toLowerCase(Locale.ROOT), new CompetitorEvidence(name, url, captured, starCount));
            if (evidence.size() == MAX_RESULTS) {
                break;
            }
        }
        var rows = List.copyOf(evidence.values());
        if (rows.isEmpty()) {
            return new SearchResult(rows, "MCP_NO_EVIDENCE: 未找到可核对的竞品", true);
        }
        return result.path("incomplete_results").asBoolean()
                ? new SearchResult(rows, "MCP_PARTIAL_RESULTS: GitHub 返回了部分搜索结果", true)
                : new SearchResult(rows, null, false);
    }
}
