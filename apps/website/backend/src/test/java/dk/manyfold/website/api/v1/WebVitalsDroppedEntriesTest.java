package dk.manyfold.website.api.v1;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import jakarta.inject.Inject;

import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;

import dk.manyfold.website.api.v1.model.WebVitalEntry;
import dk.manyfold.website.metrics.SenderLimit;
import dk.manyfold.website.metrics.WebVitalsMetrics;
import dk.manyfold.website.metrics.WebVitalsStore;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Entries that the endpoint receives and does not record. */
@QuarkusTest
class WebVitalsDroppedEntriesTest {

	// Senders in the range for documentation.
	private static final String VISITOR = sender(7);
	private static final String OTHER_VISITOR = sender(8);
	private static final String THIRD_VISITOR = sender(9);
	private static final String FAILING = "/fails";
	private static final String ENTRY = """
			{"name": "LCP", "value": 2500.0, "rating": "good", "delta": 2500.0, "id": "v4-1",
			 "navigationType": "navigate", "route": "%s", "timestamp": 1705000000000}""";

	@Inject
	WebVitalsStore store;

	@Inject
	MeterRegistry registry;

	@BeforeEach
	void resetStore() {
		store.clear();
	}

	@Test
	void aSenderOverTheLimitIsToldToWait() {
		// The test itself is the trusted proxy.
		List<String> loopback = List.of(InetAddress.getLoopbackAddress().getHostAddress());
		QuarkusMock.installMockForType(new SenderLimit(Optional.of(loopback)), SenderLimit.class);
		double before = dropped(registry, WebVitalsMetrics.DROPPED_BY_LIMIT);

		// 300 entries a minute, in batches of the largest size.
		for (int i = 0; i < 6; i++) {
			assertThat(post(VISITOR, Collections.nCopies(50, "/")).statusCode()).isEqualTo(204);
		}
		Response refused = post(VISITOR, Collections.nCopies(2, "/refused"));

		assertThat(refused.statusCode()).isEqualTo(429);
		assertThat(refused.header("Retry-After")).isEqualTo("60");
		assertThat(dropped(registry, WebVitalsMetrics.DROPPED_BY_LIMIT) - before).isEqualTo(2);
		assertThat(store.getRecent(200)).extracting(WebVitalEntry::route).containsOnly("/");
		assertThat(post(OTHER_VISITOR, Collections.nCopies(1, "/")).statusCode()).isEqualTo(204);
	}

	@Test
	void anEntryThatCannotBeRecordedDoesNotStopTheOthers() {
		var failingRegistry = new SimpleMeterRegistry();
		QuarkusMock.installMockForType(new FailingMetrics(failingRegistry), WebVitalsMetrics.class);

		Response response = post(THIRD_VISITOR, List.of("/one", FAILING, "/two"));

		assertThat(response.statusCode()).isEqualTo(204);
		assertThat(store.getRecent(10)).extracting(WebVitalEntry::route).containsExactly("/two", "/one");
		assertThat(dropped(failingRegistry, WebVitalsMetrics.DROPPED_BY_ERROR)).isEqualTo(1);
	}

	private static String sender(int host) {
		return String.join(".", "198", "51", "100", String.valueOf(host));
	}

	private static Response post(String forwardedFor, List<String> routes) {
		String entries = String.join(",", routes.stream().map(ENTRY::formatted).toList());
		return given()
				.contentType(ContentType.JSON)
				.header("X-Forwarded-For", forwardedFor)
				.body("{\"entries\": [" + entries + "], \"userAgent\": \"test\", \"url\": \"https://example.com/\"}")
				.when()
				.post("/api/v1/metrics/vitals");
	}

	private static double dropped(MeterRegistry registry, String reason) {
		return registry.get("web_vitals_dropped").tag("reason", reason).counter().count();
	}

	private static class FailingMetrics extends WebVitalsMetrics {

		FailingMetrics(MeterRegistry registry) {
			super(registry, new PrometheusMeterRegistry(PrometheusConfig.DEFAULT));
		}

		@Override
		public void record(WebVitalEntry entry) {
			if (FAILING.equals(entry.route())) {
				throw new IllegalStateException("cannot record");
			}
			super.record(entry);
		}
	}
}
