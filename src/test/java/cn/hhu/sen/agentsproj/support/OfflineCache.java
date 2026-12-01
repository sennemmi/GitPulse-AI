package cn.hhu.sen.agentsproj.support;

import cn.hhu.sen.agentsproj.agent.ResearchAgent;
import cn.hhu.sen.agentsproj.entity.RepoAnalysisRecord;
import cn.hhu.sen.agentsproj.model.ProjectAnalysis;
import cn.hhu.sen.agentsproj.repository.RepoAnalysisRepository;
import cn.hhu.sen.agentsproj.service.AnalysisCacheService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.redisson.api.*;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SuppressWarnings("unchecked")
public final class OfflineCache {
    record RedisValue(String value, Instant expires) {}

    public final ResearchAgent research = mock(ResearchAgent.class);
    public final RepoAnalysisRepository database = mock(RepoAnalysisRepository.class);
    public final RedissonClient redis = mock(RedissonClient.class);
    public final RBloomFilter<String> bloom = mock(RBloomFilter.class);
    public final RMapCache<String, String> map = mock(RMapCache.class);
    public final AnalysisCacheService service;
    public final MutableClock clock;

    private final ConcurrentHashMap<String, RepoAnalysisRecord> db = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, RedisValue> entries = new ConcurrentHashMap<>();
    private final Set<String> knownKeys = ConcurrentHashMap.newKeySet();

    public OfflineCache(MutableClock clock) {
        this.clock = clock;
        when(redis.<String>getBloomFilter(anyString())).thenReturn(bloom);
        when(redis.<String, String>getMapCache(anyString())).thenReturn(map);
        when(bloom.contains(anyString())).thenAnswer(call -> knownKeys.contains(call.getArgument(0)));
        when(bloom.add(anyString())).thenAnswer(call -> knownKeys.add(call.getArgument(0)));
        when(map.get(anyString())).thenAnswer(call -> {
            var entry = entries.get(call.getArgument(0));
            return entry != null && entry.expires().isAfter(clock.instant()) ? entry.value() : null;
        });
        when(map.fastPut(anyString(), anyString(), anyLong(), eq(TimeUnit.MILLISECONDS))).thenAnswer(call -> {
            entries.put(call.getArgument(0), new RedisValue(call.getArgument(1),
                    clock.instant().plusMillis(call.getArgument(2))));
            return true;
        });

        var locks = new ConcurrentHashMap<String, ReentrantLock>();
        when(redis.getLock(anyString())).thenAnswer(call -> {
            var lock = locks.computeIfAbsent(call.getArgument(0), ignored -> new ReentrantLock());
            RLock adapter = mock(RLock.class);
            when(adapter.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenAnswer(acquire ->
                    lock.tryLock(acquire.getArgument(0), acquire.getArgument(2)));
            doAnswer(release -> {
                lock.unlock();
                return null;
            }).when(adapter).unlock();
            return adapter;
        });
        when(database.findById(anyString())).thenAnswer(call -> Optional.ofNullable(db.get(call.getArgument(0))));
        when(database.save(any(RepoAnalysisRecord.class))).thenAnswer(call -> {
            RepoAnalysisRecord entry = call.getArgument(0);
            db.put(entry.getRepoName(), entry);
            return entry;
        });
        when(research.run(anyString())).thenAnswer(call -> analysis(call.getArgument(0)));
        service = new AnalysisCacheService(redis, database, research, new ObjectMapper(), clock,
                Duration.ofHours(1), "test", "test-model", false);
        service.init();
    }

    public void evictRedis(String key) {
        entries.remove(key);
        knownKeys.remove(key);
    }

    public static ProjectAnalysis analysis(String repo) {
        var result = new ProjectAnalysis();
        result.setFullName(repo);
        result.setOneLiner("Offline analysis for " + repo);
        return result;
    }
}
