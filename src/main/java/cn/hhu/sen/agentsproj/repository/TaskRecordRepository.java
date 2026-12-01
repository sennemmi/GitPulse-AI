package cn.hhu.sen.agentsproj.repository;

import cn.hhu.sen.agentsproj.entity.TaskRecord;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface TaskRecordRepository extends JpaRepository<TaskRecord, String> {
    Optional<TaskRecord> findByIdempotencyKey(String idempotencyKey);

    @Transactional
    @Modifying
    @Query("""
            update TaskRecord t set t.status = 'PROCESSING', t.executionAttempt = t.executionAttempt + 1,
                t.leaseUntil = :lease, t.updateTime = :now, t.errorMsg = null
            where t.taskId = :id and t.status in ('PENDING', 'RETRYING') and t.executionAttempt = :expected
            """)
    int claim(String id, int expected, LocalDateTime now, LocalDateTime lease);

    @Transactional
    @Modifying
    @Query("""
            update TaskRecord t set t.status = :status, t.resultData = :result, t.errorMsg = :error,
                t.leaseUntil = null, t.updateTime = :now
            where t.taskId = :id and t.status = 'PROCESSING' and t.executionAttempt = :attempt
              and t.leaseUntil > :now
            """)
    int settle(String id, int attempt, String status, String result, String error, LocalDateTime now);

    @Modifying
    @Query("""
            update TaskRecord t set t.status = 'FAILED', t.resultData = null, t.errorMsg = :error,
                t.leaseUntil = null, t.updateTime = :now
            where t.taskId = :id and t.status in ('PENDING', 'RETRYING') and t.executionAttempt = :expected
            """)
    int failUndelivered(String id, int expected, String error, LocalDateTime now);

    @Query("""
            select t from TaskRecord t where
                (t.status = 'PROCESSING' and t.leaseUntil <= :now)
                or t.status in ('INTENT_RECOGNIZED', 'DATA_FETCHING', 'AI_ANALYZING', 'REPORT_GENERATING')
            order by t.updateTime, t.taskId
            """)
    List<TaskRecord> findExpired(LocalDateTime now, Pageable page);

    @Modifying
    @Query("""
            update TaskRecord t set t.status = :status, t.resultData = null, t.errorMsg = :error,
                t.leaseUntil = null, t.updateTime = :now
            where t.taskId = :id and t.executionAttempt = :attempt and (
                (t.status = 'PROCESSING' and t.leaseUntil <= :now)
                or t.status in ('INTENT_RECOGNIZED', 'DATA_FETCHING', 'AI_ANALYZING', 'REPORT_GENERATING'))
            """)
    int recoverExpired(String id, int attempt, String status, String error, LocalDateTime now);
}
