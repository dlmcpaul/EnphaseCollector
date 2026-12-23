package com.hz;

import com.hz.configuration.TestEnphaseSystemInfoConfig;
import com.hz.services.InfluxMirrorService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// B7: with InfluxDB 2.x but no migration source there is no mirror and no URL
@SpringBootTest(properties = "envoy.influxdbResource.token=made-up-token")
@AutoConfigureMockMvc
@ActiveProfiles({"testing", "influxdb"})
@Import(TestEnphaseSystemInfoConfig.class)
class InfluxMigrationOffTest {

	@Autowired
	private MockMvc mvc;

	@Autowired
	private ApplicationContext context;

	@Test
	void migrationIsAbsent() throws Exception {
		mvc.perform(get("/influx-migration/status")).andExpect(status().isNotFound());
		for (String operation : new String[]{"check", "start", "repair"}) {
			mvc.perform(post("/influx-migration/" + operation).header("X-Solar-Migration", "1")).andExpect(status().isNotFound());
		}
		assertThat(context.getBeanNamesForType(InfluxMirrorService.class)).isEmpty();
		String page = mvc.perform(get("/")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		assertThat(page).contains("timeline-event").doesNotContain("migration-event", "migration-data", "migration.js");
	}
}
