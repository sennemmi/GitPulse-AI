package cn.hhu.sen.agentsproj.model;

import lombok.Data;
import java.time.LocalDateTime;
import java.time.Instant;
import java.util.List;

@Data
public class TechReport {
    public enum Quality { COMPLETE, PARTIAL, DEGRADED }

    public record CompetitorEvidence(String repoName, String url, Instant collectedAt, Long stars) {}

    private String repoName;
    private String summary;
    private String maturity;
    private List<String> techStack;
    private String coreValue;
    private List<String> riskPoints;
    private String adoptionAdvice;
    private String competitorComparison;
    private Integer score;
    private LocalDateTime generatedAt;
    private Quality quality = Quality.COMPLETE;
    private String degradationReason;
    private List<CompetitorEvidence> competitorEvidence = List.of();
}
