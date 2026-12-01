package cn.hhu.sen.agentsproj.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import cn.hhu.sen.agentsproj.model.ProjectAnalysis;
import cn.hhu.sen.agentsproj.model.TechReport;
import cn.hhu.sen.agentsproj.service.DownstreamCalls;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Component
public class ReportAgent {
    private static final Set<String> MATURITY = Set.of("Experimental", "Alpha", "Beta", "Stable");

    private final ChatClient chatClient;
    private final ObjectMapper objectMapper;
    private final GitHubCompetitorSearch competitorSearch;
    private final DownstreamCalls downstream;
    private final Clock clock;
    private final boolean demoMode;

    public ReportAgent(ChatClient.Builder builder, ObjectMapper objectMapper, GitHubCompetitorSearch competitorSearch,
                       DownstreamCalls downstream, Clock clock, @Value("${app.demo-mode:false}") boolean demoMode) {
        this.chatClient = builder.build();
        this.objectMapper = objectMapper;
        this.competitorSearch = competitorSearch;
        this.downstream = downstream;
        this.clock = clock;
        this.demoMode = demoMode;
    }

    public TechReport generateTechReport(ProjectAnalysis analysis) {
        if (demoMode) {
            return buildDemoReport(analysis);
        }
        if (analysis.getDegradationReason() != null) {
            var report = fallback(analysis, analysis.getDegradationReason());
            report.setRepoName(analysis.getFullName());
            report.setGeneratedAt(LocalDateTime.now(clock));
            return report;
        }

        String userInput = """
                项目名称：%s
                一句话定位：%s
                爆火原因：%s
                技术亮点：%s
                目标人群：%s
                快速上手：%s
                推荐标签：%s
                """.formatted(analysis.getFullName(), analysis.getOneLiner(), analysis.getWhyPopular(),
                join(analysis.getHighlights()), analysis.getTargetAudience(), analysis.getQuickStart(),
                join(analysis.getTags()));

        String json = downstream.call(DownstreamCalls.Kind.LLM, () -> chatClient.prompt()
                .system(new ClassPathResource("prompts/report-agent.st"))
                .user(userInput)
                .call()
                .content());

        TechReport report = parseReport(json, analysis);
        var search = competitorSearch.search(analysis);
        report.setRepoName(analysis.getFullName());
        report.setGeneratedAt(LocalDateTime.now(clock));
        report.setCompetitorEvidence(search.evidence());
        report.setCompetitorComparison(search.evidence().isEmpty() ? search.note() :
                search.evidence().stream().map(e -> "- [%s](%s)%s（采集时间 %s）".formatted(e.repoName(), e.url(),
                        e.stars() == null ? "" : " · " + e.stars() + " Stars", e.collectedAt()))
                        .collect(Collectors.joining("\n", "GitHub 搜索候选\n", "")));
        if (search.incomplete() && report.getQuality() == TechReport.Quality.COMPLETE) {
            report.setQuality(TechReport.Quality.PARTIAL);
            report.setDegradationReason(search.note());
        }
        log.info("[ReportAgent] repo={} quality={} reason={}", report.getRepoName(),
                report.getQuality(), report.getDegradationReason());
        return report;
    }

    private TechReport parseReport(String json, ProjectAnalysis analysis) {
        try {
            var fields = objectMapper.readTree(json == null ? "" : json.replaceAll("^```(?:json)?\\s*|\\s*```$", "").trim());
            if (fields == null || !fields.isObject() || !fields.path("summary").isTextual()
                    || !fields.path("coreValue").isTextual() || !fields.path("score").isIntegralNumber()
                    || !fields.path("score").canConvertToInt()) {
                return fallback(analysis, "REPORT_INVALID_FIELDS: 缺少有效评分");
            }
            TechReport report = objectMapper.treeToValue(fields, TechReport.class);
            if (blank(report.getSummary()) || blank(report.getCoreValue())
                    || report.getScore() < 0 || report.getScore() > 100) {
                return fallback(analysis, "REPORT_INVALID_FIELDS: 核心字段缺失或评分越界");
            }
            boolean maturityValid = report.getMaturity() != null && MATURITY.contains(report.getMaturity());
            report.setQuality(TechReport.Quality.COMPLETE);
            report.setDegradationReason(null);
            if (!maturityValid || !fields.path("adoptionAdvice").isTextual() || blank(report.getAdoptionAdvice())
                    || !validStrings(fields.path("riskPoints")) || !validStrings(fields.path("techStack"))) {
                report.setQuality(TechReport.Quality.PARTIAL);
                report.setDegradationReason("REPORT_INCOMPLETE: 成熟度、技术栈、风险或引入建议缺失");
                if (!maturityValid) {
                    report.setMaturity("Unknown");
                }
            }
            return report;
        } catch (JsonProcessingException e) {
            return fallback(analysis, "REPORT_PARSE_ERROR: 模型输出无法解析");
        }
    }

    private TechReport fallback(ProjectAnalysis analysis, String reason) {
        TechReport fallback = new TechReport();
        fallback.setSummary(analysis.getOneLiner());
        fallback.setMaturity("Unknown");
        fallback.setCoreValue(analysis.getWhyPopular());
        fallback.setQuality(TechReport.Quality.DEGRADED);
        fallback.setDegradationReason(reason);
        return fallback;
    }

    private boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private boolean validStrings(com.fasterxml.jackson.databind.JsonNode values) {
        if (!values.isArray() || values.isEmpty()) {
            return false;
        }
        for (var value : values) {
            if (!value.isTextual() || value.asText().isBlank()) {
                return false;
            }
        }
        return true;
    }

    private String join(List<String> values) {
        return values == null ? "" : values.stream().filter(Objects::nonNull).collect(Collectors.joining("、"));
    }

    private TechReport buildDemoReport(ProjectAnalysis analysis) {
        TechReport report = new TechReport();
        report.setRepoName(analysis.getFullName());
        report.setSummary(analysis.getOneLiner());
        report.setMaturity("Beta");
        report.setTechStack(analysis.getTags() == null || analysis.getTags().isEmpty()
                ? List.of("Java 21", "Spring Boot") : analysis.getTags());
        report.setCoreValue("项目已经形成从请求接入、意图识别、数据研究到报告生成的主流程，"
                + "并通过 RocketMQ、Redis 和 MySQL 具备异步化、缓存和持久化基础。");
        report.setRiskPoints(List.of(
                "真实模式仍依赖 GitHub、模型和 RocketMQ 等外部服务",
                "生产环境需要补充认证、限流策略和可观测性配置"
        ));
        report.setAdoptionAdvice("适合作为技术情报原型或内部工具继续迭代；正式上线前应切换真实凭证并补齐安全与运维能力。");
        report.setCompetitorComparison("GitHub Trending：偏实时热榜抓取；GitPulse AI：增加结构化分析、报告生成与异步任务编排。");
        report.setScore(78);
        report.setGeneratedAt(LocalDateTime.now(clock));
        return report;
    }
}
