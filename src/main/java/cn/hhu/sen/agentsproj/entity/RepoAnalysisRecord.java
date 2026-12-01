package cn.hhu.sen.agentsproj.entity;

import jakarta.persistence.*;
import lombok.Data;
import java.time.LocalDateTime;

@Data
@Entity
@Table(name = "repo_analysis_record")
public class RepoAnalysisRecord {
    @Id
    private String repoName;

    @Column(columnDefinition = "TEXT")
    private String analysisJson;
    private String analysisVersion;
    private LocalDateTime analyzedAt;
}
