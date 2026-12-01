package cn.hhu.sen.agentsproj.service;

import cn.hhu.sen.agentsproj.agent.ResearchAgent;
import cn.hhu.sen.agentsproj.entity.RepoAnalysisRecord;
import cn.hhu.sen.agentsproj.exception.RetryableWorkException;
import cn.hhu.sen.agentsproj.exception.NonRetryableException;
import cn.hhu.sen.agentsproj.model.ProjectAnalysis;
import cn.hhu.sen.agentsproj.repository.RepoAnalysisRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBloomFilter;
import org.redisson.api.RLock;
import org.redisson.api.RMapCache;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

@Slf4j
@Service
public class AnalysisCacheService {
    private static final long BLOOM_CAPACITY = 100_000L;
    private static final double BLOOM_FALSE_POSITIVE_RATE = 0.01;
    public record Metrics(long redisHits, long dbHits, long researchCalls, long staleEntries, long redisErrors) {
        public Metrics since(Metrics baseline) {
            return new Metrics(redisHits - baseline.redisHits, dbHits - baseline.dbHits,
                    researchCalls - baseline.researchCalls, staleEntries - baseline.staleEntries,
                    redisErrors - baseline.redisErrors);
        }

        public long total() {
            return redisHits + dbHits + researchCalls;
        }

        public double redisHitRate() {
            return total() == 0 ? 0 : redisHits * 100.0 / total();
        }
    }

    record RedisEntry(long analyzedAtMillis, ProjectAnalysis analysis) {}

    private final RedissonClient redissonClient;
    private final RepoAnalysisRepository analysisRepository;
    private final ResearchAgent researchAgent;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final Duration freshness;
    private final String version;

    private RBloomFilter<String> bloomFilter;
    private RMapCache<String, String> redisCache;

    private final LongAdder redisHits = new LongAdder();
    private final LongAdder dbHits = new LongAdder();
    private final LongAdder researchCalls = new LongAdder();
    private final LongAdder staleEntries = new LongAdder();
    private final LongAdder redisErrors = new LongAdder();

    public AnalysisCacheService(RedissonClient redissonClient, RepoAnalysisRepository analysisRepository,
                                ResearchAgent researchAgent, ObjectMapper objectMapper, Clock clock,
                                @Value("${app.cache.freshness:7d}") Duration freshness,
                                @Value("${app.cache.analysis-version:research-v2}") String analysisVersion,
                                @Value("${spring.ai.openai.chat.options.model:unknown}") String model,
                                @Value("${app.demo-mode:false}") boolean demoMode) {
        this.redissonClient = redissonClient;
        this.analysisRepository = analysisRepository;
        this.researchAgent = researchAgent;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.freshness = freshness;
        this.version = UUID.nameUUIDFromBytes((analysisVersion + "\n" + model + "\n" + demoMode)
                .getBytes(StandardCharsets.UTF_8)).toString();
        if (freshness.isNegative() || freshness.isZero()) {
            throw new IllegalArgumentException("分析缓存新鲜度必须为正数");
        }
    }

    @PostConstruct
    public void init() {
        bloomFilter = redissonClient.getBloomFilter("repo:bloom:filter:" + version);
        redisCache = redissonClient.getMapCache("repo:analysis:cache:" + version);
        redis(() -> bloomFilter.tryInit(BLOOM_CAPACITY, BLOOM_FALSE_POSITIVE_RATE), false);
    }

    public ProjectAnalysis getOrAnalyze(String repoName) {
        String key = repoName.trim().toLowerCase(Locale.ROOT);
        if (!key.matches("[a-z0-9-]{1,39}/[a-z0-9_.-]{1,100}")) {
            throw NonRetryableException.invalidRequest("仓库名称应为 owner/repo");
        }
        boolean known = redis(() -> bloomFilter.contains(key), false);
        if (known) {
            ProjectAnalysis cached = readRedis(key);
            if (cached != null) {
                return cached;
            }
        }

        RLock lock = redis(() -> redissonClient.getLock("lock:analyze:" + version + ":" + key), null);
        Boolean locked = lock == null ? null : redis(() -> acquire(lock), null);
        if (Boolean.FALSE.equals(locked)) {
            throw new RetryableWorkException("CACHE_LOCK_BUSY", "其他任务正在分析该项目", Duration.ofSeconds(2), null);
        }

        try {
            ProjectAnalysis cached = readRedis(key); // Recheck after acquiring the lock.
            if (cached != null) {
                if (!known) {
                    remember(key);
                }
                return cached;
            }

            var record = analysisRepository.findById(key).orElse(null);
            if (record != null) {
                Instant analyzedAt = record.getAnalyzedAt() == null ? null
                        : record.getAnalyzedAt().atZone(clock.getZone()).toInstant();
                if (version.equals(record.getAnalysisVersion()) && fresh(analyzedAt)) {
                    var analysis = parse(record.getAnalysisJson(), ProjectAnalysis.class);
                    if (analysis != null) {
                        dbHits.increment();
                        log.info("[Cache] source=db repo={}", key);
                        backfill(key, analysis, analyzedAt);
                        return analysis;
                    }
                } else {
                    staleEntries.increment();
                    log.info("[Cache] source=db outcome=stale repo={}", key);
                }
            }

            researchCalls.increment();
            log.info("[Cache] source=research repo={}", key);
            ProjectAnalysis analysis = researchAgent.run(key);
            if (analysis.getDegradationReason() != null) {
                return analysis;
            }
            Instant analyzedAt = clock.instant();
            var saved = new RepoAnalysisRecord();
            saved.setRepoName(key);
            saved.setAnalysisJson(json(analysis));
            saved.setAnalyzedAt(LocalDateTime.ofInstant(analyzedAt, clock.getZone()));
            saved.setAnalysisVersion(version);
            analysisRepository.save(saved);
            backfill(key, analysis, analyzedAt);
            return analysis;
        } finally {
            if (Boolean.TRUE.equals(locked)) {
                redis(() -> {
                    lock.unlock();
                    return true;
                }, false);
            }
        }
    }

    public Metrics metrics() {
        return new Metrics(redisHits.sum(), dbHits.sum(), researchCalls.sum(), staleEntries.sum(), redisErrors.sum());
    }

    private boolean acquire(RLock lock) {
        try {
            return lock.tryLock(10, -1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("获取分析锁时被取消", e);
        }
    }

    private ProjectAnalysis readRedis(String key) {
        String value = redis(() -> redisCache.get(key), null);
        if (value == null) {
            return null;
        }
        RedisEntry entry = parse(value, RedisEntry.class);
        if (entry == null || entry.analysis() == null || !fresh(Instant.ofEpochMilli(entry.analyzedAtMillis()))) {
            staleEntries.increment();
            redis(() -> redisCache.remove(key, value), false);
            log.info("[Cache] source=redis outcome=stale_or_invalid repo={}", key);
            return null;
        }
        redisHits.increment();
        log.info("[Cache] source=redis repo={}", key);
        return entry.analysis();
    }

    private boolean fresh(Instant analyzedAt) {
        return analyzedAt != null && analyzedAt.plus(freshness).isAfter(clock.instant());
    }

    private void backfill(String key, ProjectAnalysis analysis, Instant analyzedAt) {
        long ttl = Duration.between(clock.instant(), analyzedAt.plus(freshness)).toMillis();
        if (ttl <= 0) {
            return;
        }
        String value = json(new RedisEntry(analyzedAt.toEpochMilli(), analysis));
        redis(() -> {
            redisCache.fastPut(key, value, ttl, TimeUnit.MILLISECONDS);
            return true;
        }, false);
        remember(key);
    }

    private void remember(String key) {
        redis(() -> {
            // The Redis Bloom metadata can be evicted or cleared independently of MySQL.
            bloomFilter.tryInit(BLOOM_CAPACITY, BLOOM_FALSE_POSITIVE_RATE);
            return bloomFilter.add(key);
        }, false);
    }

    private <T> T redis(Supplier<T> operation, T fallback) {
        try {
            return operation.get();
        } catch (RedisException e) {
            redisErrors.increment();
            log.warn("[Cache] source=redis outcome=unavailable error={}", e.getClass().getSimpleName());
            return fallback;
        }
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("分析缓存序列化失败", e);
        }
    }

    private <T> T parse(String value, Class<T> type) {
        try {
            return objectMapper.readValue(value, type);
        } catch (JsonProcessingException e) {
            log.warn("[Cache] 读取缓存 JSON 失败 type={}", type.getSimpleName());
            return null;
        }
    }
}
