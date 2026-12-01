package cn.hhu.sen.agentsproj.benchmark;

import cn.hhu.sen.agentsproj.controller.AgentController.ChatRequest;
import cn.hhu.sen.agentsproj.model.TaskStatus;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@EnabledIfSystemProperty(named = "gitpulse.live-tests", matches = "true")
class AnalysisLatencyTest {
    @Autowired
    private TestRestTemplate http;

    @Test
    void measuresHttpSubmissionUntilCompleteReportIsReadable() throws Exception {
        for (String repo : List.of("microsoft/vscode", "facebook/react", "golang/go",
                "spring-projects/spring-boot", "apache/kafka")) {
            var token = http.getForEntity("/api/agent/token", JsonNode.class);
            assertThat(token.getStatusCode().is2xxSuccessful()).isTrue();
            var headers = new HttpHeaders();
            headers.set("Idempotency-Token", token.getBody().path("token").asText());
            var request = new ChatRequest("分析 https://github.com/" + repo + " 并生成技术报告");

            long start = System.nanoTime();
            var accepted = http.postForEntity("/api/agent/chat", new HttpEntity<>(request, headers), JsonNode.class);
            long acceptedAt = System.nanoTime();
            assertThat(accepted.getStatusCode().is2xxSuccessful()).isTrue();
            String id = accepted.getBody().path("taskId").asText();
            assertThat(id).isNotBlank();

            var task = pollUntilDone(id, Duration.ofMinutes(5));
            long readableAt = System.nanoTime();
            assertThat(task.path("status").asText()).isEqualTo("SUCCESS");
            assertThat(task.path("resultData").asText()).contains("技术分析报告");
            // Correlate taskId with Workflow, Cache, Downstream and MCP logs. Cache state is not forced.
            System.out.printf("真实 HTTP 延迟 repo=%s taskId=%s 提交=%dms 提交到可读=%dms 轮询间隔=250ms%n",
                    repo, id, Duration.ofNanos(acceptedAt - start).toMillis(),
                    Duration.ofNanos(readableAt - start).toMillis());
        }
    }

    private JsonNode pollUntilDone(String taskId, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            var response = http.getForEntity("/api/agent/task/{id}", JsonNode.class, taskId);
            assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
            JsonNode task = response.getBody();
            if (TaskStatus.valueOf(task.path("status").asText()).isTerminal()) {
                return task;
            }
            Thread.sleep(250);
        }
        throw new TimeoutException("等待报告超时 " + taskId);
    }
}
