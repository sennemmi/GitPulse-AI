package cn.hhu.sen.agentsproj.benchmark;

import cn.hhu.sen.agentsproj.service.AnalysisCacheService;
import cn.hhu.sen.agentsproj.support.MutableClock;
import cn.hhu.sen.agentsproj.support.OfflineCache;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class CacheHitRateTest {
    @Test
    void measuresAnIndependentHotTrafficWindow() {
        var cache = new OfflineCache(new MutableClock());
        var hot = List.of("fixture/hot-a", "fixture/hot-b", "fixture/hot-c", "fixture/hot-d");
        var dbOnly = keys("db", 10);
        var cold = keys("cold", 20);
        hot.forEach(cache.service::getOrAnalyze);
        dbOnly.forEach(cache.service::getOrAnalyze);
        dbOnly.forEach(cache::evictRedis);

        var warmup = cache.service.metrics();
        assertThat(warmup.researchCalls()).isEqualTo(14);
        // Start the measurement window at zero without resetting shared counters.
        var requests = new ArrayList<String>();
        var random = new Random(42);
        for (int i = 0; i < 70; i++) {
            requests.add(hot.get(random.nextInt(hot.size())));
        }
        requests.addAll(dbOnly);
        requests.addAll(cold);
        Collections.shuffle(requests, random);
        requests.forEach(cache.service::getOrAnalyze);

        var measured = cache.service.metrics().since(warmup);
        System.out.printf("离线缓存窗口 请求=%d Redis=%d DB回填=%d Research=%d Redis命中率=%.1f%%%n",
                measured.total(), measured.redisHits(), measured.dbHits(), measured.researchCalls(), measured.redisHitRate());
        assertThat(measured).isEqualTo(new AnalysisCacheService.Metrics(70, 10, 20, 0, 0));
        assertThat(measured.redisHitRate()).isEqualTo(70.0);
    }

    private List<String> keys(String prefix, int count) {
        return IntStream.range(0, count).mapToObj(i -> "fixture/" + prefix + "-" + i).toList();
    }
}
