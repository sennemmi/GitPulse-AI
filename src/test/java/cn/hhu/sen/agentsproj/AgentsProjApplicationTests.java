package cn.hhu.sen.agentsproj;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest
@EnabledIfSystemProperty(named = "gitpulse.live-tests", matches = "true")
class AgentsProjApplicationTests {

	@Test
	void contextLoads() {
	}

}
