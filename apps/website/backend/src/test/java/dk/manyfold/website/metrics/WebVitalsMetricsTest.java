package dk.manyfold.website.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import dk.manyfold.website.api.v1.model.WebVitalEntry;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import io.prometheus.client.CollectorRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class WebVitalsMetricsTest {

	private static final String METRIC_NAME = "LCP";
	private static final String METRIC_NAME_LOWER = "web_vitals_lcp";
	private static final String RATING_GOOD = "good";
	private static final String TEST_ID = "test-id";
	private static final double TEST_VALUE = 2500.0;
	private static final long TEST_TIMESTAMP = 1705000000000L;

	private MeterRegistry registry;
	private CollectorRegistry collectorRegistry;
	private WebVitalsMetrics metrics;

	@BeforeEach
	void setUp() {
		registry = new SimpleMeterRegistry();
		PrometheusMeterRegistry prometheusRegistry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
		collectorRegistry = prometheusRegistry.getPrometheusRegistry();
		metrics = new WebVitalsMetrics(registry, prometheusRegistry);
	}

	private void recordCls(double value) {
		metrics.record(new WebVitalEntry(
				"CLS", value, RATING_GOOD, value, TEST_ID, "navigate", "/home", TEST_TIMESTAMP));
	}

	private Double clsSample(String suffix) {
		return collectorRegistry.getSampleValue(
				"web_vitals_cls" + suffix,
				new String[]{"navigation_type", "rating", "route"},
				new String[]{"navigate", RATING_GOOD, "/home"});
	}

	private Double clsBucket(String upperBound) {
		return collectorRegistry.getSampleValue(
				"web_vitals_cls_bucket",
				new String[]{"navigation_type", "rating", "route", "le"},
				new String[]{"navigate", RATING_GOOD, "/home", upperBound});
	}

	private WebVitalEntry createEntry(String navigationType, String route) {
		return new WebVitalEntry(
				METRIC_NAME, TEST_VALUE, RATING_GOOD, TEST_VALUE,
				TEST_ID, navigationType, route, TEST_TIMESTAMP);
	}

	@Test
	void testRecordCreatesMetric() {
		WebVitalEntry entry = createEntry("navigate", "/home");

		metrics.record(entry);

		Meter meter = registry.find(METRIC_NAME_LOWER).meter();
		assertThat(meter).isNotNull();
		assertThat(meter.getId().getName()).isEqualTo(METRIC_NAME_LOWER);
	}

	@ParameterizedTest
	@CsvSource({
			"'/path?query=value', '/path'",
			"'/path?a=1&b=2', '/path'",
			"'/path#fragment', '/path'",
			"'/path?query=value#fragment', '/path'",
			"'/users/123', '/users/:id'",
			"'/items/550e8400-e29b-41d4-a716-446655440000', '/items/:uuid'",
			"'/', '/'",
			"'/about', '/about'",
			"'/?x', '/'",
			"'/#a', '/'",
			// Nothing is left before the separator.
			"'?', 'other'",
			"'#', 'other'",
			"'??', 'other'",
			"'#?x', 'other'",
			"'?x=1', 'other'"
	})
	void testSanitizeRouteStripsQueryAndFragment(String input, String expected) {
		WebVitalEntry entry = createEntry("navigate", input);

		metrics.record(entry);

		Meter meter = registry.find(METRIC_NAME_LOWER).meter();
		assertThat(meter).isNotNull();
		String routeTag = meter.getId().getTag("route");
		assertThat(routeTag).isEqualTo(expected);
	}

	@Test
	void testClsKeepsItsFraction() {
		recordCls(0.02);
		recordCls(0.1);
		recordCls(0.3);

		assertThat(clsBucket("0.01")).isEqualTo(0.0);
		assertThat(clsBucket("0.025")).isEqualTo(1.0);
		assertThat(clsBucket("0.1")).isEqualTo(2.0);
		assertThat(clsBucket("0.25")).isEqualTo(2.0);
		assertThat(clsBucket("0.5")).isEqualTo(3.0);
		assertThat(clsSample("_count")).isEqualTo(3.0);
		assertThat(clsSample("_sum")).isCloseTo(0.42, within(1e-9));
	}

	@ParameterizedTest
	@ValueSource(doubles = {-0.1, Double.NaN})
	void testClsLeavesOutAValueThatIsNotAScore(double value) {
		recordCls(0.02);
		recordCls(value);

		assertThat(clsSample("_count")).isEqualTo(1.0);
		assertThat(clsSample("_sum")).isEqualTo(0.02);
	}

	@Test
	void testBlankRouteReturnsUnknown() {
		// Note: @NotBlank validation prevents blank routes at the API level,
		// but the sanitizeRoute method still handles this case defensively
		WebVitalEntry entry = createEntry("navigate", "   ");

		metrics.record(entry);

		Meter meter = registry.find(METRIC_NAME_LOWER).meter();
		assertThat(meter).isNotNull();
		String routeTag = meter.getId().getTag("route");
		assertThat(routeTag).isEqualTo("unknown");
	}

	@Test
	void testNullNavigationTypeRecordsAsUnknown() {
		WebVitalEntry entry = createEntry(null, "/home");

		metrics.record(entry);

		Meter meter = registry.find(METRIC_NAME_LOWER).meter();
		assertThat(meter).isNotNull();
		String navTypeTag = meter.getId().getTag("navigation_type");
		assertThat(navTypeTag).isEqualTo("unknown");
	}

	@Test
	void testUnknownNavigationTypeIsFoldedIntoOther() {
		metrics.record(createEntry("attacker-controlled-value", "/home"));

		Meter meter = registry.find(METRIC_NAME_LOWER).tag("navigation_type", WebVitalsMetrics.OTHER).meter();
		assertThat(meter).isNotNull();
	}

	@Test
	void testRouteWithUnexpectedCharactersIsFoldedIntoOther() {
		metrics.record(createEntry("navigate", "/<script>alert(1)</script>"));

		assertThat(registry.find(METRIC_NAME_LOWER).tag("route", WebVitalsMetrics.OTHER).meter()).isNotNull();
	}

	@Test
	void testDistinctRoutesAreBounded() {
		for (int i = 0; i < WebVitalsMetrics.MAX_ROUTES + 25; i++) {
			metrics.record(createEntry("navigate", "/page-" + Integer.toString(i, 36) + "x"));
		}

		long routes = registry.find(METRIC_NAME_LOWER).meters().stream()
				.map(meter -> meter.getId().getTag("route"))
				.distinct()
				.count();
		assertThat(routes).isEqualTo(WebVitalsMetrics.MAX_ROUTES + 1L);
	}
}
