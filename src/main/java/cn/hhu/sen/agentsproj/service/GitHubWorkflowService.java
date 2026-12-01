package cn.hhu.sen.agentsproj.service;

import java.util.List;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.ObjectMapper;

import cn.hhu.sen.agentsproj.agent.IntentAgent;
import cn.hhu.sen.agentsproj.agent.ReportAgent;
import cn.hhu.sen.agentsproj.entity.TaskRecord;
import cn.hhu.sen.agentsproj.exception.NonRetryableException;
import cn.hhu.sen.agentsproj.model.ProjectAnalysis;
import cn.hhu.sen.agentsproj.model.RepoItem;
import cn.hhu.sen.agentsproj.model.TaskStatus;
import cn.hhu.sen.agentsproj.model.TechReport;
import cn.hhu.sen.agentsproj.model.WorkflowContext;
import cn.hhu.sen.agentsproj.repository.TaskRecordRepository;
import cn.hhu.sen.agentsproj.tools.GitHubTools;
import cn.hhu.sen.agentsproj.tools.ImageTools;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class GitHubWorkflowService {

    private final ChatClient chatClient;
    private final GitHubTools gitHubTools;
    private final ReportAgent reportAgent;
    private final ImageTools imageTools;
    private final ReportExportService reportExportService;
    private final ObjectMapper objectMapper;
    private final IntentAgent intentAgent;
    private final TaskRecordRepository taskRepository;
    private final WorkflowStore store;
    private final OutboxPublisher publisher;
    private final AnalysisCacheService analysisCacheService;
    private final DownstreamCalls downstream;
    private final TransactionTemplate submission;
    private final Clock clock;
    private final Duration leaseDuration;
    private final int maxAttempts;
    private final boolean demoMode;

    public GitHubWorkflowService(ChatClient.Builder chatClientBuilder,
                                 GitHubTools gitHubTools,
                                 ReportAgent reportAgent,
                                 ImageTools imageTools,
                                 ReportExportService reportExportService,
                                 ObjectMapper objectMapper,
                                 IntentAgent intentAgent,
                                 TaskRecordRepository taskRepository,
                                 WorkflowStore store,
                                 OutboxPublisher publisher,
                                 AnalysisCacheService analysisCacheService,
                                 DownstreamCalls downstream,
                                 PlatformTransactionManager transactionManager,
                                 Clock clock,
                                 @Value("${app.workflow.task-timeout:25m}") Duration taskTimeout,
                                 @Value("${app.workflow.execution-max-attempts:3}") int maxAttempts,
                                 @Value("${app.demo-mode:false}") boolean demoMode) {
        this.chatClient = chatClientBuilder.build();
        this.gitHubTools = gitHubTools;
        this.reportAgent = reportAgent;
        this.imageTools = imageTools;
        this.reportExportService = reportExportService;
        this.objectMapper = objectMapper;
        this.intentAgent = intentAgent;
        this.taskRepository = taskRepository;
        this.store = store;
        this.publisher = publisher;
        this.analysisCacheService = analysisCacheService;
        this.downstream = downstream;
        this.submission = new TransactionTemplate(transactionManager);
        this.clock = clock;
        this.leaseDuration = taskTimeout.plusMinutes(1);
        this.maxAttempts = Math.max(1, maxAttempts);
        this.demoMode = demoMode;
    }

    public String submitTask(WorkflowContext ctx) {
        return submitTask(ctx, null).getTaskId();
    }

    public TaskRecord submitTask(WorkflowContext ctx, String idempotencyKey) {
        IntentAgent.IntentResult result = intentAgent.recognizeIntent(ctx.getUserMessage());
        ctx.setRepoHint(result.repoHint());

        TaskRecord task = new TaskRecord();
        task.setTaskId(ctx.getSessionId());
        task.setIdempotencyKey(idempotencyKey);
        task.setIntent(result.intent());
        task.setRepoHint(result.repoHint());
        task.setUserMessage(ctx.getUserMessage());
        task.setStatus(TaskStatus.PENDING.name());

        try {
            return submission.execute(status -> {
                var outbox = store.create(task);
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        publisher.afterCommit(outbox.getId());
                    }
                });
                return task;
            });
        } catch (DataIntegrityViolationException collision) {
            if (idempotencyKey == null) {
                throw collision;
            }
            return taskRepository.findByIdempotencyKey(idempotencyKey).orElseThrow(() -> collision);
        }
    }

    public void processTask(String taskId, int expectedAttempt) {
        var now = LocalDateTime.now(clock);
        if (taskRepository.claim(taskId, expectedAttempt, now, now.plus(leaseDuration)) == 0) {
            log.debug("[Workflow] 跳过已领取或已结束的消息 taskId={} expectedAttempt={}", taskId, expectedAttempt);
            return;
        }

        TaskRecord task = taskRepository.findById(taskId).orElseThrow();
        if (task.getExecutionAttempt() != expectedAttempt + 1 || task.getTaskStatus() != TaskStatus.PROCESSING
                || task.getLeaseUntil() == null || !task.getLeaseUntil().isAfter(LocalDateTime.now(clock))) {
            log.info("[Workflow] 领取后租约已失效 taskId={} expectedAttempt={}", taskId, expectedAttempt);
            return;
        }
        WorkflowContext ctx = WorkflowContext.builder().sessionId(taskId)
                .repoHint(task.getRepoHint()).userMessage(task.getUserMessage()).build();
        log.info("[Workflow] 开始执行 taskId={} attempt={} taskAgeMs={}", taskId,
                task.getExecutionAttempt(), task.getCreateTime() == null ? null
                        : Duration.between(task.getCreateTime(), now).toMillis());
        long start = System.nanoTime();

        String result;
        try {
            result = switch (task.getIntent()) {
                case "FETCH_TRENDING" -> executeFetchTrending(ctx);
                case "ANALYZE_ONLY" -> executeAnalyzeOnly(ctx);
                case "ANALYZE_AND_PUBLISH" -> executeFullPipeline(ctx);
                case "DIRECT_PUBLISH" -> executeDirectPublish(ctx);
                default -> formatTechReport(executeResearchAndGenerate(ctx));
            };
            if (result == null || result.isBlank()) {
                throw new IllegalStateException("工作流未产出结果");
            }
        } catch (RuntimeException e) {
            if (Thread.currentThread().isInterrupted()) {
                throw e; // The lease recovery path handles interrupted workers and process exits.
            }
            handleExecutionFailure(task, e);
            return;
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new IllegalStateException("工作流执行已取消");
        }
        String degradation = ctx.getTechReport() != null ? ctx.getTechReport().getDegradationReason()
                : ctx.getAnalysis() != null ? ctx.getAnalysis().getDegradationReason() : null;
        settle(task, degradation == null ? TaskStatus.SUCCESS : TaskStatus.DEGRADED, result, degradation);
        log.info("[Workflow] 执行结束 taskId={} processingMs={}", taskId,
                Duration.ofNanos(System.nanoTime() - start).toMillis());
    }

    private void settle(TaskRecord task, TaskStatus status, String result, String error) {
        int updated = taskRepository.settle(task.getTaskId(), task.getExecutionAttempt(), status.name(),
                result, error, LocalDateTime.now(clock));
        log.info("[Workflow] 终态 taskId={} status={} committed={}", task.getTaskId(), status, updated == 1);
    }

    private void handleExecutionFailure(TaskRecord task, RuntimeException error) {
        String message = WorkflowRetry.describe(error);
        var delay = WorkflowRetry.delay(error, task.getExecutionAttempt());
        if (delay.isPresent() && task.getExecutionAttempt() < maxAttempts) {
            var due = LocalDateTime.now(clock).plus(delay.get());
            boolean scheduled = store.retry(task, due, message, false);
            log.warn("[Workflow] 执行重试 taskId={} attempt={} due={} scheduled={} error={}", task.getTaskId(),
                    task.getExecutionAttempt(), due, scheduled, message);
            return;
        }
        settle(task, TaskStatus.FAILED, null, message);
    }

    @Scheduled(fixedDelayString = "${app.workflow.recovery-scan-ms:5000}")
    public void recoverExpiredTasks() {
        var now = LocalDateTime.now(clock);
        for (TaskRecord task : taskRepository.findExpired(now, PageRequest.of(0, 50))) {
            try {
                String error = "WORKER_LEASE_EXPIRED: 任务执行超时或 Worker 退出";
                if (task.getExecutionAttempt() < maxAttempts) {
                    store.retry(task, now, error, true);
                } else {
                    store.recoverFailed(task, error);
                }
            } catch (RuntimeException e) {
                log.error("[Workflow] 恢复任务失败 taskId={}", task.getTaskId(), e);
            }
        }
    }

    private String executeFetchTrending(WorkflowContext ctx) {
        List<RepoItem> repos = gitHubTools.fetchTrendingRepos("", "daily");
        ctx.setTrendingRepos(repos);
        return formatTrendingList(repos);
    }

    private String executeAnalyzeOnly(WorkflowContext ctx) {
        String fullName = resolveTargetRepo(ctx);
        ProjectAnalysis analysis = analysisCacheService.getOrAnalyze(fullName);
        ctx.setAnalysis(analysis);
        return formatAnalysis(analysis);
    }

    private String executeFullPipeline(WorkflowContext ctx) {
        TechReport report = executeResearchAndGenerate(ctx);

        String imagePrompt = buildImagePrompt(ctx.getAnalysis());
        String imageUrl = imageTools.generateImage(imagePrompt);
        ctx.setImageUrl(imageUrl);
        String exportPath = reportExportService.export(
                ctx.getSessionId(),
                report.getRepoName() + " 技术分析报告",
                formatTechReport(report),
                report.getTechStack(),
                imageUrl);

        return "技术报告已导出。\n\n" + formatTechReport(report)
                + "\n\n图片：" + imageUrl + "\n\n导出文件：" + exportPath;
    }

    private TechReport executeResearchAndGenerate(WorkflowContext ctx) {
        String fullName = resolveTargetRepo(ctx);
        
        ProjectAnalysis analysis = analysisCacheService.getOrAnalyze(fullName);
        ctx.setAnalysis(analysis);

        TechReport report = reportAgent.generateTechReport(analysis);
        ctx.setTechReport(report);
        return report;
    }

    private String executeDirectPublish(WorkflowContext ctx) {
        String extracted;
        if (demoMode) {
            DirectPublishRequest request = new DirectPublishRequest(
                    "GitPulse AI 直接导出",
                    ctx.getUserMessage(),
                    List.of("GitPulse AI", "demo"),
                    "");
            String exportPath = reportExportService.export(ctx.getSessionId(), request.title(),
                    request.body(), request.tags(), request.imageUrl());
            return "直接导出成功！\n\n文件：" + exportPath;
        }

        extracted = downstream.call(DownstreamCalls.Kind.LLM, () -> chatClient.prompt()
                .system(new ClassPathResource("prompts/direct-publish-agent.st"))
                .user(ctx.getUserMessage())
                .call()
                .content());

        try {
            String cleanJson = extracted.replaceAll("```json|```", "").trim();
            DirectPublishRequest request = objectMapper.readValue(cleanJson, DirectPublishRequest.class);

            TechReport report = new TechReport();
            report.setRepoName("direct-publish");
            report.setSummary(request.title());
            report.setCoreValue(request.body());
            report.setTechStack(request.tags());
            String exportPath = reportExportService.export(ctx.getSessionId(), request.title(),
                    request.body(), request.tags(), request.imageUrl());

            return "直接导出成功！\n\n标题：" + request.title()
                    + "\n图片：" + request.imageUrl() + "\n文件：" + exportPath;
        } catch (Exception e) {
            log.error("[Workflow] 直接发布解析失败", e);
            throw new NonRetryableException("PARSE_ERROR", "解析发布内容失败: " + e.getMessage(), e);
        }
    }

    public record DirectPublishRequest(String title, String body, List<String> tags, String imageUrl) {}

    private String resolveTargetRepo(WorkflowContext ctx) {
        String hint = ctx.getRepoHint();

        if (hint != null && !hint.startsWith("TRENDING")) {
            return hint;
        }

        List<RepoItem> repos = ctx.getTrendingRepos();
        if (repos == null || repos.isEmpty()) {
            repos = gitHubTools.fetchTrendingRepos("", "daily");
            ctx.setTrendingRepos(repos);
        }

        int index = 0;
        if (hint != null && hint.startsWith("TRENDING_N:")) {
            try {
                index = Integer.parseInt(hint.split(":")[1]) - 1;
                index = Math.max(0, Math.min(index, repos.size() - 1));
            } catch (Exception e) {
                index = 0;
            }
        }

        if (repos.isEmpty()) {
            throw NonRetryableException.invalidRequest("GitHub 热榜没有可分析的项目");
        }
        String fullName = repos.get(index).getFullName();
        log.info("[Workflow] 使用热榜第{}名: {}", index + 1, fullName);
        return fullName;
    }

    private String buildImagePrompt(ProjectAnalysis analysis) {
        return "科技感海报，主题为%s，%s，蓝色调，简洁现代风格"
                .formatted(analysis.getOneLiner(),
                        analysis.getHighlights() != null && !analysis.getHighlights().isEmpty()
                                ? analysis.getHighlights().get(0) : "");
    }

    private String formatTrendingList(List<RepoItem> repos) {
        StringBuilder sb = new StringBuilder("📈 今日 GitHub 热榜\n\n");
        for (int i = 0; i < repos.size(); i++) {
            RepoItem r = repos.get(i);
            sb.append("%d. **%s**\n   %s\n\n"
                    .formatted(i + 1, r.getFullName(), r.getDescription()));
        }
        return sb.toString();
    }

    private String formatAnalysis(ProjectAnalysis a) {
        return """
                📊 项目分析：%s
                
                **定位**：%s
                **爆火原因**：%s
                **技术亮点**：%s
                **目标人群**：%s
                **快速上手**：`%s`
                """.formatted(a.getFullName(), a.getOneLiner(), a.getWhyPopular(),
                a.getHighlights() != null ? String.join(" / ", a.getHighlights()) : "",
                a.getTargetAudience(), a.getQuickStart()) + (a.getDegradationReason() == null
                        ? "" : "\n**降级原因**：" + a.getDegradationReason() + "\n");
    }

    private String formatTechReport(TechReport r) {
        return """
                📋 技术分析报告
                
                **项目**：%s
                **定位**：%s
                **成熟度**：%s
                **评分**：%s
                **报告质量**：%s
                
                **核心技术价值**：
                %s
                
                **技术栈**：%s
                **风险点**：%s
                **引入建议**：%s
                **竞品对比**：%s
                """.formatted(
                r.getRepoName(),
                r.getSummary(),
                r.getMaturity(),
                r.getScore() != null ? r.getScore() + "/100" : "未评分",
                r.getDegradationReason() == null ? r.getQuality() : r.getQuality() + " · " + r.getDegradationReason(),
                r.getCoreValue(),
                r.getTechStack() != null ? String.join(" / ", r.getTechStack()) : "",
                r.getRiskPoints() != null ? String.join(" / ", r.getRiskPoints()) : "",
                r.getAdoptionAdvice(),
                r.getCompetitorComparison() != null ? r.getCompetitorComparison() : "暂无可核对的候选");
    }
}
