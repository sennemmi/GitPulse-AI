package cn.hhu.sen.agentsproj.service;

import cn.hhu.sen.agentsproj.entity.RepoAnalysisRecord;
import cn.hhu.sen.agentsproj.support.MutableClock;
import cn.hhu.sen.agentsproj.support.OfflineCache;
import org.junit.jupiter.api.Test;
import org.redisson.client.RedisConnectionException;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AnalysisCacheUnitTest {
    @Test
    void dbBackfillRemembersBloomAndOnlyUsesRemainingFreshness() {
        var clock = new MutableClock();
        var cache = new OfflineCache(clock);
        var original = cache.service.getOrAnalyze(" Owner/RePo ");
        clock.advance(Duration.ofMinutes(59));
        cache.evictRedis("owner/repo");

        assertThat(cache.service.getOrAnalyze("owner/repo")).isEqualTo(original);
        verify(cache.map).fastPut(eq("owner/repo"), anyString(), eq(60_000L), eq(TimeUnit.MILLISECONDS));
        verify(cache.bloom, times(2)).add("owner/repo");
        assertThat(cache.service.getOrAnalyze("OWNER/REPO")).isEqualTo(original);
        assertThat(cache.service.metrics()).isEqualTo(new AnalysisCacheService.Metrics(1, 1, 1, 0, 0));

        clock.advance(Duration.ofMinutes(1));
        cache.service.getOrAnalyze("owner/repo");
        verify(cache.research, times(2)).run("owner/repo");
        assertThat(cache.service.metrics()).isEqualTo(new AnalysisCacheService.Metrics(1, 1, 2, 1, 0));
    }

    @Test
    void legacyRecordsRefreshAndRedisOutageIsCountedSeparately() {
        var cache = new OfflineCache(new MutableClock());
        var legacy = new RepoAnalysisRecord();
        legacy.setRepoName("owner/legacy");
        legacy.setAnalysisJson("{}");
        cache.database.save(legacy);
        cache.service.getOrAnalyze("owner/legacy");
        verify(cache.research).run("owner/legacy");

        when(cache.bloom.contains("owner/legacy")).thenThrow(new RedisConnectionException("offline"));
        when(cache.map.get("owner/legacy")).thenThrow(new RedisConnectionException("offline"));
        when(cache.redis.getLock(anyString())).thenThrow(new RedisConnectionException("offline"));
        when(cache.map.fastPut(anyString(), anyString(), anyLong(), any())).thenThrow(new RedisConnectionException("offline"));
        assertThat(cache.service.getOrAnalyze("owner/legacy").getFullName()).isEqualTo("owner/legacy");
        assertThat(cache.service.metrics()).isEqualTo(new AnalysisCacheService.Metrics(0, 1, 1, 1, 4));
    }
}
