package cn.hhu.sen.agentsproj.repository;

import cn.hhu.sen.agentsproj.entity.OutboxMessage;
import cn.hhu.sen.agentsproj.entity.OutboxMessage.Status;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.LocalDateTime;
import java.util.List;

public interface OutboxMessageRepository extends JpaRepository<OutboxMessage, Long> {
    List<OutboxMessage> findTop50ByStatusAndNextAttemptAtLessThanEqualOrderByNextAttemptAtAscIdAsc(
            Status status, LocalDateTime now);

    @Modifying
    @Query("""
            update OutboxMessage m set m.sendAttempts = m.sendAttempts + 1, m.nextAttemptAt = :lease
            where m.id = :id and m.status = :pending and m.sendAttempts = :previous
              and m.nextAttemptAt <= :now
            """)
    int claim(long id, Status pending, int previous, LocalDateTime now, LocalDateTime lease);

    @Modifying
    @Query("""
            update OutboxMessage m set m.status = :status, m.nextAttemptAt = :due, m.lastError = :error
            where m.id = :id and m.status = :pending and m.sendAttempts = :attempt
            """)
    int settle(long id, Status pending, int attempt, Status status, LocalDateTime due, String error);
}
