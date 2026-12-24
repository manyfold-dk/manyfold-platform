package dk.manyfold.website.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

import dk.manyfold.website.api.v1.model.LayeredHealthResponse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * What the public health answer says about the alerts, on a healthy cluster,
 * for each way Prometheus can answer or fail. The backend's own deep check asks
 * Prometheus too; a stand-in gives the answer it has in each case.
 */
class UnmeasuredAlertsTest {

	private HttpServer deepHealth;
	private volatile int deepStatusCode = 200;
	private volatile String deepStatus = "healthy";

	@BeforeEach
	void startDeepHealth() throws IOException {
		deepHealth = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		deepHealth.createContext("/deep", exchange -> {
			byte[] bytes = ("{\"status\":\"" + deepStatus + "\"}").getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(deepStatusCode, bytes.length);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(bytes);
			}
		});
		deepHealth.start();
	}

	@AfterEach
	void stopDeepHealth() {
		deepHealth.stop(0);
	}

	/** A Prometheus with no series, on which the matching queries fail. */
	private static PrometheusHealthClient prometheus(Predicate<String> fails, String failure) {
		return new PrometheusHealthClient() {
			@Override
			public Optional<Double> queryInstant(String query) throws PrometheusQueryException {
				if (fails.test(query)) {
					throw new PrometheusQueryException(failure);
				}
				return Optional.empty();
			}

			@Override
			public Map<String, Double> queryInstantByName(String query) {
				return Map.of();
			}
		};
	}

	private LayeredHealthResponse healthWith(PrometheusHealthClient prometheus) {
		HealthAggregationService service = new HealthAggregationService();
		service.prometheusClient = prometheus;
		service.kubernetesClient = new HealthyCluster();
		service.objectMapper = new ObjectMapper();
		service.podApps = Optional.empty();
		service.argocdOutOfSyncMinutes = 15;
		service.deepHealthUrl = "http://" + deepHealth.getAddress().getHostString() + ":"
				+ deepHealth.getAddress().getPort() + "/deep";
		return service.collectHealth();
	}

	private static void assertAlertsNotCounted(LayeredHealthResponse health) {
		assertThat(health.firingAlerts()).isNull();
		assertThat(health.activeAlerts()).isEmpty();
	}

	@Test
	void noAlertFiringIsHealthyWithZero() {
		LayeredHealthResponse health = healthWith(prometheus(query -> false, ""));

		assertThat(health.overallStatus()).isEqualTo(LayeredHealthResponse.STATUS_HEALTHY);
		assertThat(health.firingAlerts()).isZero();
	}

	@Test
	void anUnreachablePrometheusStaysDegradedWithoutACount() {
		deepStatus = "degraded";
		LayeredHealthResponse health = healthWith(prometheus(query -> true, "connection refused"));

		assertThat(health.overallStatus()).isEqualTo(LayeredHealthResponse.STATUS_DEGRADED);
		assertAlertsNotCounted(health);
	}

	@Test
	void aPrometheusThatAnswersWithAnErrorStaysDegradedWithoutACount() {
		deepStatus = "degraded";
		LayeredHealthResponse health = healthWith(prometheus(query -> true, "Prometheus answered 503"));

		assertThat(health.overallStatus()).isEqualTo(LayeredHealthResponse.STATUS_DEGRADED);
		assertAlertsNotCounted(health);
	}

	/** The deep check waits for Prometheus as long as its reader waits for it. */
	@Test
	void aPrometheusThatNeverAnswersStaysUnhealthyWithoutACount() {
		deepStatusCode = 500;
		LayeredHealthResponse health = healthWith(prometheus(query -> true, "request timed out"));

		assertThat(health.overallStatus()).isEqualTo(LayeredHealthResponse.STATUS_UNHEALTHY);
		assertAlertsNotCounted(health);
	}

	@Test
	void aFailedAlertQueryAloneIsUnknownNotHealthy() {
		LayeredHealthResponse health = healthWith(
				prometheus(query -> query.contains("ALERTS"), "query failed"));

		assertThat(health.applications().status()).isEqualTo(LayeredHealthResponse.STATUS_HEALTHY);
		assertThat(health.overallStatus()).isEqualTo(LayeredHealthResponse.STATUS_UNKNOWN);
		assertAlertsNotCounted(health);
	}

	/** Every node ready, every pod running. */
	private static final class HealthyCluster extends KubernetesHealthClient {

		HealthyCluster() {
			super(null);
		}

		@Override
		public ClusterHealth getClusterHealth() {
			return new ClusterHealth(3, 3, 10, 10, 0, 0, List.of());
		}

		@Override
		public List<PodHealth> getNamespacePodHealth(String namespace) {
			return List.of(new PodHealth(namespace, "pod-1", "Running", 0));
		}

		@Override
		public List<PodHealth> getNamespacePodHealth(String namespace, String labelKey, String labelValue) {
			return getNamespacePodHealth(namespace);
		}
	}
}
