package cn.hhu.sen.agentsproj.controller;

import cn.hhu.sen.agentsproj.entity.TaskRecord;
import cn.hhu.sen.agentsproj.config.TaskMdc;
import cn.hhu.sen.agentsproj.exception.SentinelFallback;
import cn.hhu.sen.agentsproj.model.WorkflowContext;
import cn.hhu.sen.agentsproj.repository.TaskRecordRepository;
import cn.hhu.sen.agentsproj.service.GitHubWorkflowService;
import com.alibaba.csp.sentinel.Entry;
import com.alibaba.csp.sentinel.SphU;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;
import java.time.Duration;

@Slf4j
@RestController
@RequestMapping("/api/agent")
public class AgentController {

    private final GitHubWorkflowService workflowService;
    private final TaskRecordRepository taskRepository;
    private final RedissonClient redissonClient;

    public AgentController(GitHubWorkflowService workflowService,
                           TaskRecordRepository taskRepository,
                           RedissonClient redissonClient) {
        this.workflowService = workflowService;
        this.taskRepository = taskRepository;
        this.redissonClient = redissonClient;
    }

    @GetMapping("/token")
    public ResponseEntity<Map<String, String>> getIdempotentToken() {
        String token = UUID.randomUUID().toString().replace("-", "");
        redissonClient.getBucket("idempotent:token:" + token)
                .set("unused", Duration.ofMinutes(5));
        return ResponseEntity.ok(Map.of("token", token));
    }

    @PostMapping("/chat")
    public ResponseEntity<Map<String, String>> chat(
            @RequestBody ChatRequest request,
            @RequestHeader("Idempotency-Token") String token) {

        if (request == null || request.message() == null || request.message().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of(
                    "code", "INVALID_REQUEST",
                    "message", "message 不能为空"
            ));
        }

        if (token.isBlank() || token.length() > 64) {
            return invalidToken();
        }
        var existing = taskRepository.findByIdempotencyKey(token);
        if (existing.isPresent()) {
            return submitted(existing.get());
        }

        RBucket<String> bucket = redissonClient.getBucket("idempotent:token:" + token);
        if (!"unused".equals(bucket.get())) {
            // A racing request may have committed since the first lookup.
            return taskRepository.findByIdempotencyKey(token)
                    .map(this::submitted).orElseGet(this::invalidToken);
        }

        String taskId = UUID.randomUUID().toString().replace("-", "");
        try (Entry entry = SphU.entry("analyzeRepo")) {
            return TaskMdc.withContext(Map.of("sessionId", taskId, "taskId", taskId), () -> {
                var ctx = WorkflowContext.builder().userMessage(request.message()).sessionId(taskId).build();
                TaskRecord accepted = workflowService.submitTask(ctx, token);
                log.info("[Agent] 已接受 taskId={} status={}", accepted.getTaskId(), accepted.getStatus());
                return submitted(accepted);
            });
        } catch (BlockException e) {
            return taskRepository.findByIdempotencyKey(token)
                    .map(this::submitted).orElseGet(() -> SentinelFallback.handleBlock(request, token, e));
        }
    }

    private ResponseEntity<Map<String, String>> invalidToken() {
        return ResponseEntity.status(409)
                .body(Map.of("code", "INVALID_TOKEN", "message", "幂等 Token 无效或已过期"));
    }

    private ResponseEntity<Map<String, String>> submitted(TaskRecord task) {
        return ResponseEntity.ok(Map.of("taskId", task.getTaskId(), "status", task.getStatus()));
    }

    @GetMapping("/task/{taskId}")
    public ResponseEntity<TaskRecord> getTaskStatus(@PathVariable String taskId) {
        return taskRepository.findById(taskId)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    public record ChatRequest(String message) {}
}
