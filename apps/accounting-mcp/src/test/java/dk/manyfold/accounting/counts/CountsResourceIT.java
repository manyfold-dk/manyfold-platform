package dk.manyfold.accounting.counts;

import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.serverError;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static io.restassured.RestAssured.given;
import static io.restassured.RestAssured.when;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.tomakehurst.wiremock.WireMockServer;
import dk.manyfold.accounting.integrations.IntegrationAudit;
import dk.manyfold.accounting.integrations.mcp.IntegrationWriteMcpTool;
import io.quarkiverse.mcp.server.Tool;
import io.quarkiverse.mcp.server.ToolArg;
import io.quarkiverse.mcp.server.test.McpAssured;
import io.quarkiverse.mcp.server.test.McpAssured.McpStreamableTestClient;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code GET /api/counts} over HTTP, with the real Dinero client against a stand-in vendor; and its
 * role in both directions: it opens this call and no other, and no other role opens it.
 */
@QuarkusTest
class CountsResourceIT {

  private static final String ROLE = "accounting-counts-reader";
  private static final WireMockServer VENDOR = new WireMockServer(8091);

  private final List<String> audited = new ArrayList<>();

  @BeforeAll
  static void startVendor() {
    VENDOR.start();
  }

  @AfterAll
  static void stopVendor() {
    VENDOR.stop();
  }

  @BeforeEach
  void setUp() {
    VENDOR.resetAll();
    VENDOR.stubFor(
        post(urlEqualTo("/oauth/token"))
            .willReturn(okJson("{\"access_token\":\"t\",\"expires_in\":3600}")));
    QuarkusMock.installMockForType(
        new IntegrationAudit() {
          @Override
          public void record(
              String vendor,
              String subject,
              String method,
              String path,
              int status,
              long bytes,
              long durationMs) {
            audited.add(subject + " " + method + " " + path + " " + status);
          }
        },
        IntegrationAudit.class);
  }

  /**
   * One number read and one not. The exact body is the contract: a missing number is an explicit
   * null, and nothing of the vendor's answer passes through.
   */
  @Test
  @TestSecurity(user = "status-screen", roles = ROLE)
  void answersTheCountAndTheMissingNumber() {
    VENDOR.stubFor(
        get(urlPathEqualTo("/v1/999888/invoices"))
            .willReturn(
                okJson(
                    "{\"Collection\":[{\"Status\":\"Booked\",\"ContactName\":\"Example\"}],"
                        + "\"Pagination\":{\"ResultWithoutFilter\":3}}")));
    VENDOR.stubFor(
        get(urlPathEqualTo("/v1/999888/files")).willReturn(serverError().withBody("Example")));

    String body = when().get("/api/counts").then().statusCode(200).extract().asString();

    String time = "\"\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\dZ\"";
    assertTrue(
        body.matches(
            "\\{\"unpaidInvoices\":\\{\"count\":3,\"asOf\":"
                + time
                + ",\"reason\":null},"
                + "\"receiptsWithoutVoucher\":\\{\"count\":null,\"asOf\":"
                + time
                + ",\"reason\":\"vendor-unavailable\",\"windowDays\":90}}"),
        body);
    assertEquals(List.of("status-screen GET api/counts 200"), audited);
  }

  @Test
  void refusesACallerWithoutAToken() {
    when().get("/api/counts").then().statusCode(401);

    assertEquals(List.of("anonymous GET api/counts 401"), audited);
    VENDOR.verify(0, anyRequestedFor(anyUrl()));
  }

  @Test
  @TestSecurity(
      user = "agent",
      roles = {"integration-reader", "integration-writer"})
  void refusesTheOtherRoles() {
    when().get("/api/counts").then().statusCode(403);

    assertEquals(List.of("agent GET api/counts 403"), audited);
    VENDOR.verify(0, anyRequestedFor(anyUrl()));
  }

  @Test
  @TestSecurity(user = "status-screen", roles = ROLE)
  void theRoleOpensNoOtherRestCall() {
    for (String path : List.of("dinero/v1/organizations", "economic/accounts")) {
      when().get("/api/integrations/" + path).then().statusCode(403);
      when().head("/api/integrations/" + path).then().statusCode(403);
    }
    given()
        .header("Idempotency-Key", "counts-role")
        .multiPart(
            "file",
            "receipt.pdf",
            "%PDF-1.7".getBytes(StandardCharsets.US_ASCII),
            "application/pdf")
        .post("/api/integrations/dinero/files")
        .then()
        .statusCode(403);

    VENDOR.verify(0, anyRequestedFor(anyUrl()));
  }

  @Test
  @TestSecurity(user = "status-screen", roles = ROLE)
  void theRoleOpensNoMcpTool() {
    try (McpStreamableTestClient client = McpAssured.newConnectedStreamableClient()) {
      client
          .when()
          .toolsCall("integration_get")
          .withArguments(Map.of("service", "dinero", "path", "v1/organizations"))
          .withAssert(response -> {
            assertTrue(response.isError());
            String text = response.content().get(0).asText().text();
            assertTrue(text.contains("403"), text);
          })
          .send()
          .thenAssertResults();
      int writeTools = 0;
      for (Method method : IntegrationWriteMcpTool.class.getDeclaredMethods()) {
        Tool tool = method.getAnnotation(Tool.class);
        if (tool == null) {
          continue;
        }
        writeTools++;
        client
            .when()
            .toolsCall(tool.name())
            .withArguments(arguments(method))
            .withErrorAssert(error ->
                assertTrue(
                    error.message().contains("ForbiddenException"),
                    tool.name() + ": " + error.message()))
            .send()
            .thenAssertResults();
      }
      assertEquals(7, writeTools);
    }

    VENDOR.verify(0, anyRequestedFor(anyUrl()));
  }

  /** Every argument of the tool: a missing one is refused before the role is checked. */
  private static Map<String, Object> arguments(Method method) {
    Map<String, Object> arguments = new HashMap<>();
    for (Parameter parameter : method.getParameters()) {
      arguments.put(parameter.getAnnotation(ToolArg.class).name(), "1");
    }
    return arguments;
  }
}
