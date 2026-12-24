package dk.manyfold.website.api.v1;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.CoreMatchers.equalTo;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.Matchers.hasEntry;

import java.util.List;

import jakarta.inject.Inject;

import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;

import dk.manyfold.website.api.v1.model.LayeredHealthResponse;
import dk.manyfold.website.health.HealthAggregationService;

import io.restassured.response.Response;
import org.junit.jupiter.api.Test;

@QuarkusTest
class LayeredHealthResourceTest {

	@Inject
	HealthAggregationService healthAggregationService;

	@Test
	void testHealthSummaryEndpoint() {
		given().when()
				.get("/api/v1/health/summary")
				.then()
				.statusCode(200)
				.body("overall", notNullValue())
				.body("timestamp", notNullValue());
	}

	@Test
	void summaryCarriesOneSignalPerRowOfThePublicPicture() {
		Response response = given().when().get("/api/v1/health/summary");

		assertThat(response.statusCode()).isEqualTo(200);
		for (String row : new String[]{
				"infrastructure", "network", "cluster", "applications",
				"edge", "identity", "delivery", "observability"}) {
			assertThat(response.jsonPath().getString(row))
					.as("summary row %s", row)
					.isIn("healthy", "degraded", "unhealthy", "unknown");
		}
	}

	@Test
	void alertCountIsTheNumberOfAlertsNotTheNumberOfSummaries() {
		// The mock reports no firing alerts. The old code returned the size of a
		// list that held a single "Multiple Alerts" placeholder, so any number of
		// firing alerts rendered as "1 active alert(s)" on the public page.
		Response response = given().when().get("/api/v1/health/summary");

		assertThat(response.jsonPath().getInt("activeAlerts")).isZero();
	}

	@Test
	void anAlertCountNobodyMeasuredIsNullNotZero() {
		LayeredHealthResponse measured = healthAggregationService.aggregateHealth();
		QuarkusMock.installMockForType(new HealthAggregationService() {
			@Override
			public LayeredHealthResponse aggregateHealth() {
				return LayeredHealthResponse.of(
						LayeredHealthResponse.STATUS_UNKNOWN,
						measured.infrastructure(),
						measured.network(),
						measured.cluster(),
						measured.platform(),
						measured.pipelines(),
						measured.applications(),
						List.of(),
						null);
			}
		}, HealthAggregationService.class);

		// Present and null: a reader that finds no key could fall back to zero.
		given().when().get("/api/v1/health").then().statusCode(200)
				.body("overallStatus", equalTo("unknown"))
				.body("$", hasEntry("firingAlerts", null));
		given().when().get("/api/v1/health/summary").then().statusCode(200)
				.body("overall", equalTo("unknown"))
				.body("$", hasEntry("activeAlerts", null));
	}

	@Test
	void layeredHealthReportsTheNetworkLayer() {
		Response response = given().when().get("/api/v1/health");

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.jsonPath().getString("network.status")).isNotBlank();
		assertThat(response.jsonPath().getString("network.cilium.name")).isEqualTo("Cilium");
		assertThat(response.jsonPath().getString("network.hubble.name")).isEqualTo("Hubble");
	}

	@Test
	void layeredHealthNamesNoAlertOnThePublicResponse() {
		// The response is public: it carries how many alerts are firing, never
		// which ones or where.
		Response response = given().when().get("/api/v1/health");

		assertThat(response.jsonPath().getInt("firingAlerts")).isZero();
		assertThat(response.jsonPath().getList("activeAlerts")).isEmpty();
	}
}
