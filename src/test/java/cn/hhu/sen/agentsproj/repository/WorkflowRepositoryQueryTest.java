package cn.hhu.sen.agentsproj.repository;

import cn.hhu.sen.agentsproj.entity.OutboxMessage;
import cn.hhu.sen.agentsproj.entity.TaskRecord;
import jakarta.persistence.EntityManager;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.hibernate.dialect.MySQLDialect;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.Query;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

class WorkflowRepositoryQueryTest {
    @Test
    void hibernateParsesTheActualWorkflowQueriesWithoutJdbc() {
        try (var registry = new StandardServiceRegistryBuilder()
                .applySetting("hibernate.dialect", MySQLDialect.class.getName())
                .applySetting("hibernate.boot.allow_jdbc_metadata_access", false)
                .applySetting("hibernate.hbm2ddl.auto", "none")
                .build();
             var factory = new MetadataSources(registry)
                     .addAnnotatedClass(TaskRecord.class).addAnnotatedClass(OutboxMessage.class)
                     .buildMetadata().buildSessionFactory();
             EntityManager session = factory.createEntityManager()) {
            int queryCount = 0;
            for (var repository : new Class<?>[]{TaskRecordRepository.class, OutboxMessageRepository.class}) {
                for (var method : repository.getDeclaredMethods()) {
                    Query query = method.getAnnotation(Query.class);
                    if (query == null) {
                        continue;
                    }
                    var compiled = session.createQuery(query.value());
                    assertThat(compiled.getParameters()).allSatisfy(parameter ->
                            assertThat(Arrays.stream(method.getParameters()).anyMatch(
                                    argument -> argument.getName().equals(parameter.getName()))).isTrue());
                    queryCount++;
                }
            }
            assertThat(queryCount).isEqualTo(7);
        }
    }
}
