package dk.manyfold.accounting.integrations;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static dk.manyfold.accounting.integrations.economic.EconomicTestConfig.AGREEMENT_GRANT;
import static dk.manyfold.accounting.integrations.economic.EconomicTestConfig.APP_SECRET;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.github.tomakehurst.wiremock.WireMockServer;
import dk.manyfold.accounting.integrations.economic.EconomicProxyClient;
import dk.manyfold.accounting.integrations.economic.EconomicTestConfig;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import jakarta.inject.Inject;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.NotAuthorizedException;
import jakarta.ws.rs.WebApplicationException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The read audit trail covers the callers the role gate turns away (issue #397): the gate used to
 * throw before the audited block, so an unauthorized read left no record. Also: e-conomic is a
 * registered vendor, reachable read-only, and its tokens never reach the audit trail.
 */
@QuarkusTest
class IntegrationGatewayTest {

  @Inject IntegrationGateway gateway;

  private CapturingAudit audit;

  /** One recorded read. */
  record Entry(String vendor, String subject, String method, String path, int status) {}

  /** Keeps what the gateway records instead of logging it. */
  static class CapturingAudit extends IntegrationAudit {
    final List<Entry> entries = new ArrayList<>();

    @Override
    public void record(
        String vendor,
        String subject,
        String method,
        String path,
        int status,
        long bytes,
        long durationMs) {
      entries.add(new Entry(vendor, subject, method, path, status));
    }
  }

  @BeforeEach
  void captureAudit() {
    audit = new CapturingAudit();
    QuarkusMock.installMockForType(audit, IntegrationAudit.class);
  }

  @Test
  @TestSecurity(user = "outsider")
  void aCallerWithoutTheReaderRoleIsRecordedAs403() {
    assertThrows(
        ForbiddenException.class,
        () -> gateway.read("dinero", "GET", "v1/{organizationId}/contacts", null));

    assertEquals(
        List.of(new Entry("dinero", "outsider", "GET", "v1/{organizationId}/contacts", 403)),
        audit.entries);
  }

  @Test
  void anUnauthenticatedCallerIsRecordedAs401() {
    assertThrows(
        NotAuthorizedException.class,
        () -> gateway.read("dinero", "GET", "v1/{organizationId}/contacts", null));

    assertEquals(
        List.of(new Entry("dinero", "anonymous", "GET", "v1/{organizationId}/contacts", 401)),
        audit.entries);
  }

  @Test
  @TestSecurity(user = "reader", roles = "integration-reader")
  void aReaderRejectedByAGuardrailIsRecordedWithItsStatus() {
    WebApplicationException e =
        assertThrows(
            WebApplicationException.class,
            () -> gateway.read("no-such-vendor", "GET", "v1/organizations", null));

    assertEquals(404, e.getResponse().getStatus());
    assertEquals(
        List.of(new Entry("no-such-vendor", "reader", "GET", "v1/organizations", 404)),
        audit.entries);
  }

  /**
   * A registered vendor answers the inert 503 of its proxy; an unregistered one would answer 404.
   * The proxy is a blank-token instance pinned at localhost, so the test never depends on the
   * environment it runs in and can never reach the live API.
   */
  @Test
  @TestSecurity(user = "reader", roles = "integration-reader")
  void economicIsARegisteredVendor() {
    EconomicProxyClient inert =
        EconomicTestConfig.client(
            EconomicTestConfig.of("http://localhost:8091", null, null, 1024, 1000));
    QuarkusMock.installMockForType(inert, EconomicProxyClient.class);
    for (String method : List.of("GET", "HEAD")) {
      WebApplicationException e =
          assertThrows(
              WebApplicationException.class,
              () -> gateway.read("economic", method, "accounts", null));
      assertEquals(503, e.getResponse().getStatus());
    }
    assertEquals(
        List.of(
            new Entry("economic", "reader", "GET", "accounts", 503),
            new Entry("economic", "reader", "HEAD", "accounts", 503)),
        audit.entries);
  }

  @Test
  @TestSecurity(user = "reader", roles = "integration-reader")
  void economicRefusesEveryMethodButGetAndHead() {
    List<String> refused = List.of("POST", "PUT", "PATCH", "DELETE", "OPTIONS", "TRACE");
    for (String method : refused) {
      WebApplicationException e =
          assertThrows(
              WebApplicationException.class,
              () -> gateway.read("economic", method, "accounts", null));
      assertEquals(405, e.getResponse().getStatus(), method);
    }
    assertEquals(
        refused.stream().map(m -> new Entry("economic", "reader", m, "accounts", 405)).toList(),
        audit.entries);
  }

  /** The tokens reach e-conomic as headers; the audit line of the same read holds neither. */
  @Test
  @TestSecurity(user = "reader", roles = "integration-reader")
  void economicTokensReachTheVendorButNotTheAudit() {
    WireMockServer wireMock = new WireMockServer(wireMockConfig().dynamicPort());
    wireMock.start();
    EconomicProxyClient client =
        EconomicTestConfig.client(EconomicTestConfig.configured(wireMock.baseUrl()));
    try {
      wireMock.stubFor(get(urlEqualTo("/accounts?pagesize=10")).willReturn(okJson("{}")));
      QuarkusMock.installMockForType(client, EconomicProxyClient.class);

      ProxyResult res = gateway.read("economic", "GET", "accounts", "pagesize=10");

      assertEquals(200, res.status());
      wireMock.verify(
          1,
          getRequestedFor(urlEqualTo("/accounts?pagesize=10"))
              .withHeader("X-AppSecretToken", equalTo(APP_SECRET))
              .withHeader("X-AgreementGrantToken", equalTo(AGREEMENT_GRANT)));
      assertEquals(List.of(new Entry("economic", "reader", "GET", "accounts", 200)), audit.entries);
      String recorded = audit.entries.toString();
      assertFalse(recorded.contains(APP_SECRET));
      assertFalse(recorded.contains(AGREEMENT_GRANT));
    } finally {
      EconomicTestConfig.close(client);
      wireMock.stop();
    }
  }
}
