package com.hz;

import com.codeborne.selenide.WebDriverRunner;
import com.hz.configuration.TestEnphaseSystemInfoConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.openqa.selenium.Dimension;
import org.openqa.selenium.chrome.ChromeOptions;
import org.openqa.selenium.logging.LogEntry;
import org.openqa.selenium.logging.LogType;
import org.openqa.selenium.remote.RemoteWebDriver;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.BrowserWebDriverContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;

import static com.codeborne.selenide.CollectionCondition.size;
import static com.codeborne.selenide.Condition.attribute;
import static com.codeborne.selenide.Condition.cssClass;
import static com.codeborne.selenide.Condition.disabled;
import static com.codeborne.selenide.Condition.enabled;
import static com.codeborne.selenide.Condition.exactText;
import static com.codeborne.selenide.Condition.hidden;
import static com.codeborne.selenide.Condition.text;
import static com.codeborne.selenide.Condition.visible;
import static com.codeborne.selenide.Selenide.$;
import static com.codeborne.selenide.Selenide.$$;
import static com.codeborne.selenide.Selenide.executeJavaScript;
import static com.codeborne.selenide.Selenide.open;
import static com.codeborne.selenide.Selenide.refresh;
import static com.codeborne.selenide.Selenide.sleep;
import static org.assertj.core.api.Assertions.assertThat;

// The Migration tab in a browser.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"testing", "influxdb"})
@Import(TestEnphaseSystemInfoConfig.class)
@Testcontainers
class InfluxMigrationBrowserTest {

	private static final String MARKUP = "<b>markup</b>";
	private static final Duration LONG = Duration.ofSeconds(30);

	@Container
	static BrowserWebDriverContainer<?> chrome = new BrowserWebDriverContainer<>()
			.withCapabilities(new ChromeOptions().addArguments("--headless=new"))
			.withAccessToHost(true);

	@LocalServerPort
	int appPort;

	private RemoteWebDriver driver;

	@DynamicPropertySource
	static void properties(DynamicPropertyRegistry registry) {
		InfluxServers.emptySource();
		InfluxServers.emptyTarget(InfluxServers.V210);
		seed();
		registry.add("envoy.influxdbResource.host", () -> "127.0.0.1");
		registry.add("envoy.influxdbResource.port", () -> InfluxServers.v2(InfluxServers.V210).getFirstMappedPort());
		registry.add("envoy.influxdbResource.token", () -> InfluxServers.TOKEN);
		registry.add("envoy.influxdbMigrationSource.host", () -> "127.0.0.1");
		registry.add("envoy.influxdbMigrationSource.port", () -> InfluxServers.v18().getFirstMappedPort());
		registry.add("envoy.influxdbMigrationSource.user", () -> InfluxServers.USER);
		registry.add("envoy.influxdbMigrationSource.password", () -> InfluxServers.PASSWORD);
	}

	// Three days, up to now so that going back can be READY
	private static void seed() {
		long now = Instant.now().toEpochMilli();
		List<String> lines = new ArrayList<>();
		for (int i = 0; i < 144; i++) {
			long time = now - i * Duration.ofMinutes(30).toMillis();
			lines.add("solar.production.current value=" + i + " " + time);
			lines.add("solar.consumption.current value=" + i + " " + time);
			lines.add(MARKUP + " value=" + i + " " + time);
		}
		InfluxServers.write18(lines.toArray(String[]::new));
	}

	@Test
	void migrationTab() {
		ChromeOptions options = new ChromeOptions().addArguments("--headless=new");
		options.setCapability("goog:loggingPrefs", Map.of("browser", "ALL"));
		browser(options);
		driver.manage().window().setSize(new Dimension(1200, 2600));
		open("http://host.testcontainers.internal:%d/solar".formatted(appPort));

		checkAndCopy();
		reload();
		statusRequestFails();
		stalledRunAndServerBehind();

		driver.manage().window().setSize(new Dimension(375, 2600));
		assertThat((Long) executeJavaScript("return window.innerWidth;")).isEqualTo(375L);
		assertFits("done");
		assertConsole();
	}

	private void checkAndCopy() {
		$("#migration-event").click();
		$("#mig-source").shouldHave(text("127.0.0.1:"), LONG);
		$("#mig-check-button").shouldBe(enabled);
		assertPrimary("mig-check-button");
		$("#mig-check-button").click();
		$("#mig-check-title").shouldHave(exactText("Check passed"), LONG);
		$("#mig-start-button").shouldBe(enabled);
		assertPrimary("mig-start-button");
		$("#mig-next").shouldBe(hidden);

		$("#mig-start-button").shouldBe(enabled).click();
		$("#mig-step").shouldHave(exactText("Finished copying to InfluxDB 2.x"), LONG);
		$("#mig-percent").shouldHave(exactText("100"));
		$("#mig-next").shouldBe(visible);
		$("#mig-rollback").shouldHave(attribute("data-status", "READY"), LONG);
		$("#mig-rollback-title").shouldHave(exactText("You can go back to InfluxDB 1.8 now"));
		assertPrimary();
		assertMarkupIsText();
	}

	private void reload() {
		refresh();
		$("#migration-event").click();
		$("#mig-step").shouldHave(exactText("Finished copying to InfluxDB 2.x"), LONG);
		$("#mig-points").shouldHave(text("432 of"));
		$$("#mig-metric-rows tr").shouldHave(size(3));
		assertMarkupIsText();
	}

	// It is shown, takes back READY and recovers by itself
	private void statusRequestFails() {
		executeJavaScript("window.realFetch = window.fetch; window.fetch = () => Promise.reject(new Error('down'));");
		$("#migration-event").click();
		$("#mig-offline").shouldHave(text("Cannot reach the application"), LONG);
		$("#mig-rollback").shouldHave(attribute("data-status", "UNKNOWN"));
		$("#mig-start-button").shouldBe(disabled);
		assertPrimary();
		executeJavaScript("window.fetch = window.realFetch;");
		$("#mig-offline").shouldBe(hidden, LONG);
		$("#mig-rollback").shouldHave(attribute("data-status", "READY"), LONG);
	}

	// Made up from the real status
	private void stalledRunAndServerBehind() {
		executeJavaScript("""
				window.fetch = async (url, options) => {
				    const status = await (await window.realFetch(url, options)).json();
				    Object.assign(status.run, {state: "RUNNING", elapsedSeconds: 120, lastProgressAt: status.run.startedAt});
				    Object.assign(status.rollback, {status: "NOT_READY", reason: "made-up reason", from: status.run.startedAt});
				    return new Response(JSON.stringify(status));
				};""");
		$("#migration-event").click();
		$("#mig-stalled").shouldBe(visible, LONG);
		$("#mig-rollback-title").shouldHave(exactText("Not ready to go back to InfluxDB 1.8"));
		$("#mig-rollback-reason").shouldHave(exactText("made-up reason"));
		$("#mig-rollback-range").shouldHave(text("Affected time: from"));
		$("#mig-check-button").shouldBe(disabled);
		$("#mig-start-button").shouldBe(disabled);
		$("#mig-repair-button").shouldBe(disabled);
		executeJavaScript("window.fetch = window.realFetch;");
		$("#mig-stalled").shouldBe(hidden, LONG);
		$("#mig-start-button").shouldBe(enabled);
	}

	private void assertConsole() {
		// proves that the console is captured before relying on it
		executeJavaScript("console.log('end of migration test');");
		List<String> console = driver.manage().logs().get(LogType.BROWSER).getAll().stream()
				.filter(entry -> entry.getLevel().intValue() >= Level.INFO.intValue())
				.map(LogEntry::getMessage)
				.toList();
		assertThat(console).anyMatch(message -> message.contains("end of migration test"))
				.noneMatch(message -> message.contains("Content Security Policy"));
	}

	// Every state of the page, from made-up answers of the server
	@Test
	void everyState() throws IOException {
		browser(new ChromeOptions().addArguments("--headless=new"));
		driver.manage().window().setSize(new Dimension(1280, 800));
		open("http://host.testcontainers.internal:%d/solar".formatted(appPort));
		$("#migration-event").click();
		$("#mig-check-button").shouldBe(enabled, LONG);
		List<String> screens = List.of("not_started", "checking", "check_passed", "check_failed", "running", "stalled", "failed", "done", "not_ready");
		for (String screen : screens) {
			stub(screen);
			assertPrimary(PRIMARY.getOrDefault(screen, new String[0]));
			assertThat((String) executeJavaScript(CONTRAST_FAILURES)).as(screen).isEmpty();
			$("#mig-offline").shouldBe(hidden);
			if (screen.equals("running") || screen.equals("stalled")) {
				// the answer, the percent and the bar without scrolling
				assertOnFirstScreen("mig-bar", screen);
			}
		}
		assertQuietLists();
		assertWording();

		driver.manage().window().setSize(new Dimension(375, 800));
		for (String screen : screens) {
			stub(screen);
			assertFits(screen);
			if (screen.equals("running") || screen.equals("failed")) {
				assertOnFirstScreen(screen.equals("failed") ? "mig-error-text" : "mig-now-percent", screen + " on a phone");
			}
		}
	}

	private void assertOnFirstScreen(String id, String screen) {
		assertThat((Boolean) executeJavaScript("return document.getElementById(arguments[0]).getBoundingClientRect().bottom <= window.innerHeight;", id))
				.as(id + " without scrolling, " + screen).isTrue();
	}

	private void assertFits(String screen) {
		assertThat((Long) executeJavaScript("const e = document.getElementById('migration-data'); return e.scrollWidth - e.clientWidth;"))
				.as(screen + " wider than the page").isZero();
	}

	// screens not listed have no primary button
	private static final Map<String, String[]> PRIMARY = Map.of(
			"not_started", new String[]{"mig-check-button"},
			"check_passed", new String[]{"mig-start-button"},
			"check_failed", new String[]{"mig-check-button"},
			"failed", new String[]{"mig-start-button"},
			"not_ready", new String[]{"mig-repair-button"});

	private void assertPrimary(String... ids) {
		$$("#migration-data .button.is-primary").shouldHave(size(ids.length));
		for (String id : ids) {
			$("#" + id).shouldHave(cssClass("is-primary")).shouldBe(enabled);
		}
	}

	// Polling an unchanged check must not touch the lists, or screen readers read them again
	private void assertQuietLists() throws IOException {
		for (String screen : List.of("check_passed", "check_failed")) {
			stub(screen);
			executeJavaScript("""
					window.listChanges = 0;
					window.listObserver = new MutationObserver(m => window.listChanges += m.length);
					['mig-problems', 'mig-not-copied-list'].forEach(id =>
					  window.listObserver.observe(document.getElementById(id), {childList: true, subtree: true, characterData: true}));""");
			for (int i = 0; i < 3; i++) {
				$("#migration-event").click();
				sleep(500);
			}
			assertThat((Long) executeJavaScript("window.listObserver.disconnect(); return window.listChanges;")).as(screen).isZero();
		}
	}

	private void assertWording() throws IOException {
		stub("not_ready");
		String page = executeJavaScript("return document.getElementById('migration-data').textContent.replace(/\\s+/g, ' ');");
		assertThat(page)
				.contains("Existing readings on the old server are never changed or deleted, only missing ones added.")
				.contains("Copy missing readings back")
				.doesNotContain("Complete the old server", "never changes or deletes anything", "at any time");
	}

	// Contrast of the text of the buttons, of the labels on the rollback box and of the error boxes, and of the focus outline
	private static final String CONTRAST_SETUP = """
			const c = document.createElement('canvas'); c.width = c.height = 1; const x = c.getContext('2d', {willReadFrequently:true});
			const rgba = v => { x.clearRect(0,0,1,1); x.fillStyle = v; x.fillRect(0,0,1,1); const d = x.getImageData(0,0,1,1).data; return [d[0],d[1],d[2],d[3]/255]; };
			const over = (f,b) => [0,1,2].map(i => f[i]*f[3] + b[i]*(1-f[3]));
			const lum = a => a.slice(0,3).map(v => { v/=255; return v<=0.03928 ? v/12.92 : Math.pow((v+0.055)/1.055,2.4); }).reduce((s,v,i) => s + v*[0.2126,0.7152,0.0722][i], 0);
			const bg = e => { const chain = []; for (; e; e = e.parentElement) chain.unshift(rgba(getComputedStyle(e).backgroundColor)); return chain.reduce((b,f) => over(f,b), [255,255,255]); };
			const ratio = (a,b) => Math.round((Math.max(lum(a),lum(b))+0.05)/(Math.min(lum(a),lum(b))+0.05)*100)/100;
			const found = [];
			for (const e of document.querySelectorAll('#migration-data .button, #mig-rollback dt, #mig-rollback dd, #mig-rollback p, #mig-rollback summary, #mig-rollback-title, .mig-alert span, .mig-alert li')) {
			  if (!e.getClientRects().length || !e.textContent.trim()) continue;
			  const name = e.matches('.button') ? e.id + (e.disabled ? ' disabled' : e.classList.contains('is-primary') ? ' primary' : ' enabled') : (e.id || e.tagName);
			  found.push([name, ratio(over(rgba(getComputedStyle(e).color), bg(e)), bg(e))]);
			}
			""";

	private static final String CONTRAST_FAILURES = CONTRAST_SETUP + """
			return found.filter(f => f[1] < 4.5).map(f => f.join(' ')).join(', ');""";

	private void stub(String screen) throws IOException {
		executeJavaScript("const body = arguments[0]; window.fetch = async () => new Response(body);",
				new ObjectMapper().writeValueAsString(status(screen)));
		$("#migration-event").click();
		sleep(700);
		executeJavaScript("window.scrollTo(0,0)");
	}

	// 44 metrics, as a system with 40 panels has
	private static Map<String, Object> status(String screen) {
		String time = "2026-03-01T10:15:00Z";
		String state = switch (screen) {
			case "not_started" -> "IDLE";
			case "checking" -> "CHECKING";
			case "check_passed" -> "READY";
			case "running", "stalled" -> "RUNNING";
			case "check_failed", "failed" -> "FAILED";
			default -> "DONE";
		};
		boolean started = !screen.equals("not_started");
		boolean checkOnly = screen.equals("checking") || screen.equals("check_passed") || screen.equals("check_failed");
		boolean copied = started && !checkOnly;
		boolean finished = state.equals("DONE");
		List<Object> metrics = new ArrayList<>();
		for (int i = 0; copied && i < 44; i++) {
			String metric = finished || i < 17 ? "VERIFIED" : i > 17 ? "WAITING" : screen.equals("failed") ? "FAILED" : "COPYING";
			long done = metric.equals("VERIFIED") ? 350400 : metric.equals("WAITING") ? 0 : 120000;
			String name = i % 3 == 0 ? "solar.panel.121200000" + (100 + i) + ".production.current.watts.inverter" : "solar.panel.1212000000" + (10 + i);
			metrics.add(map("name", name, "status", metric, "pointsDone", done, "pointsTotal", 350400));
		}
		long total = metrics.size() * 350400L;
		long done = finished ? total : copied ? 17 * 350400 + 120000 : 0;
		String problem = "InfluxDB 2.x keeps data for 30 days but the old server keeps it for 365 days. Raise the retention of the bucket, then check again.";
		String problem2 = "InfluxDB 2.x: HTTP 401 unauthorized: {\"code\":\"unauthorized\",\"message\":\"unauthorized access\"} while reading bucket solardb_autogen_retention_policy_of_organisation_hzindustries at http://influxdb2:8086/api/v2/buckets";
		String error = screen.equals("check_failed") ? problem : screen.equals("failed") ? "InfluxDB 2.x: Failed to connect to influxdb2/172.18.0.5:8086: connect timed out after 10000ms while writing metric solar.panel.121200000027" : null;
		boolean hasCheck = started && !screen.equals("checking");
		Object check = !hasCheck ? null : map("ok", !screen.equals("check_failed"),
				"problems", screen.equals("check_failed") ? List.of(problem, problem2) : List.of(),
				"notCopied", List.of(map("name", "weather", "reason", "has tags")),
				"sourceVersion", "1.8.10", "targetVersion", "2.7.12",
				"sourceRetentionDays", 365, "targetRetentionDays", screen.equals("check_failed") ? 30 : 365, "checkedAt", time);
		boolean notReady = screen.equals("not_ready");
		String reason = "The old server holds every reading of the last 7 days. 'Copy missing readings back' compares everything.";
		if (!started) {
			reason = "Not checked yet";
		} else if (notReady) {
			reason = "240 readings are still waiting to be written to the old server. Old server: timeout";
		}
		return map("source", map("host", "influxdb", "port", 8086),
				"target", map("host", "influxdb2", "port", 8086, "org", "hzindustries"),
				"run", map("state", state, "direction", started && !checkOnly ? "COPY" : null, "error", error,
						"startedAt", started ? time : null,
						"lastProgressAt", !started ? null : screen.equals("stalled") ? time : "2026-03-01T10:18:18Z",
						"percent", total == 0 ? 0 : done * 100 / total, "pointsDone", done, "pointsTotal", total,
						"currentMetric", state.equals("RUNNING") ? "solar.panel.121200000117.production.current.watts.inverter" : null,
						"metricsDone", finished ? 44 : copied ? 17 : 0, "metricsTotal", metrics.size(),
						"elapsedSeconds", started ? 200 : 0,
						"estimatedSecondsLeft", state.equals("RUNNING") ? 312 : null, "metrics", metrics),
				"check", check,
				"mirror", map("queuedReadings", notReady ? 240 : 0, "droppedReadings", notReady ? 12 : 0),
				"rollback", map("status", !started ? "CHECKING" : notReady ? "NOT_READY" : "READY", "reason", reason,
						"from", notReady ? "2026-03-01T09:15:00Z" : null, "to", notReady ? "2026-03-01T10:05:00Z" : null,
						"newestReading", started ? time : null, "checkedAt", started ? time : null));
	}

	// Like Map.of, but keeps null values
	private static Map<String, Object> map(Object... pairs) {
		Map<String, Object> result = new LinkedHashMap<>();
		for (int i = 0; i < pairs.length; i += 2) {
			result.put((String) pairs[i], pairs[i + 1]);
		}
		return result;
	}

	private void browser(ChromeOptions options) {
		org.testcontainers.Testcontainers.exposeHostPorts(appPort);
		driver = new RemoteWebDriver(chrome.getSeleniumAddress(), options, false);
		WebDriverRunner.setWebDriver(driver);
	}

	// The browser container runs one session at a time
	@AfterEach
	void quit() {
		driver.quit();
	}

	private void assertMarkupIsText() {
		$$("#mig-metric-rows td").findBy(exactText(MARKUP)).shouldBe(visible);
		$$("#mig-metric-rows b").shouldHave(size(0));
	}
}
