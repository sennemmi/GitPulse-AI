package cn.hhu.sen.agentsproj.config;

import cn.hhu.sen.agentsproj.exception.RetryableWorkException;
import com.alibaba.csp.sentinel.Entry;
import com.alibaba.csp.sentinel.SphU;
import com.alibaba.csp.sentinel.Tracer;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import com.alibaba.csp.sentinel.slots.block.degrade.circuitbreaker.CircuitBreakerStrategy;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;
import jakarta.annotation.PostConstruct;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.time.Duration;
import java.util.function.Supplier;

@Configuration
public class SentinelConfig {
    static final String LLM_RESOURCE = "llmCall";

    public static <T> T callLlm(Supplier<T> operation) {
        Entry entry = null;
        try {
            entry = SphU.entry(LLM_RESOURCE);
            return operation.get();
        } catch (BlockException e) {
            throw new RetryableWorkException("LLM_CIRCUIT_OPEN", "AI 服务熔断", Duration.ofSeconds(10), e);
        } catch (RuntimeException | Error e) {
            Tracer.trace(e);
            throw e;
        } finally {
            if (entry != null) {
                entry.exit();
            }
        }
    }

    @PostConstruct
    public void initRules() {
        initFlowRules();
        initDegradeRules();
    }

    private void initFlowRules() {
        FlowRule flowRule = new FlowRule();
        flowRule.setResource("analyzeRepo");
        flowRule.setGrade(RuleConstant.FLOW_GRADE_QPS);
        flowRule.setCount(10);
        FlowRuleManager.loadRules(List.of(flowRule));
    }

    private void initDegradeRules() {
        DegradeRule degradeRule = new DegradeRule();
        degradeRule.setResource(LLM_RESOURCE);
        degradeRule.setGrade(CircuitBreakerStrategy.ERROR_RATIO.getType());
        degradeRule.setCount(0.5);
        degradeRule.setStatIntervalMs(10000);
        degradeRule.setTimeWindow(10);
        degradeRule.setMinRequestAmount(5);
        DegradeRuleManager.loadRules(List.of(degradeRule));
    }
}
