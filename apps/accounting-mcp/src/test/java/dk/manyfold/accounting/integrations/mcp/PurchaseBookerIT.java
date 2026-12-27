package dk.manyfold.accounting.integrations.mcp;

import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static io.restassured.RestAssured.given;
import static io.restassured.RestAssured.when;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.tomakehurst.wiremock.WireMockServer;
import dk.manyfold.accounting.integrations.model.IntegrationWrite;
import dk.manyfold.accounting.integrations.model.IntegrationWriteStatus;
import io.quarkiverse.mcp.server.Tool;
import io.quarkiverse.mcp.server.ToolArg;
import io.quarkiverse.mcp.server.test.McpAssured;
import io.quarkiverse.mcp.server.test.McpAssured.McpStreamableTestClient;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The purchase role through the real front doors, against a stand-in vendor and a real ledger: what
 * it opens, and that every rule holds before anything is booked. The limits are DKK 1000 and EUR
 * 100 (application.properties, %test).
 */
@QuarkusTest
class PurchaseBookerIT {

  private static final String ROLE = "accounting-purchase-booker";
  private static final String USER = "booker";
  private static final String CREATE = "dinero_create_purchase_voucher";
  private static final String BOOK = "dinero_book_purchase_voucher";
  private static final String VOUCHERS = "/v1/999888/vouchers/purchase/";
  private static final WireMockServer VENDOR = new WireMockServer(8091);

  /** A purchase within every rule, as the caller sends it and as Dinero returns it. */
  private static final String REQUEST =
      """
      {"PurchaseType":"credit","FileGuid":"file-1","ContactGuid":"contact-1",
       "VoucherDate":"2026-01-31",
       "Lines":[{"Description":"Example","AccountNumber":7301,"VatCode":"I25","Amount":750},
                {"Description":"Example","AccountNumber":7302,"VatCode":"I25","Amount":250}]}\
      """;

  private static final String DRAFT =
      """
      {"Status":"Draft","PurchaseType":"credit","FileGuid":"file-1","CurrencyKey":"DKK",
       "Timestamp":"00000000000017B7",
       "Lines":[{"AmountInclVatValue":750},{"AmountInclVatValue":250}],
       "VoucherTotals":[{"Type":"SubTotal","Total":800},{"Type":"Total","Total":1000}]}\
      """;

  /** Each a change to {@link #DRAFT} that one rule refuses, with a word of the refusal. */
  private static final Map<String[], String> REFUSED_DRAFTS =
      Map.of(
          new String[] {"\"Status\":\"Draft\"", "\"Status\":\"Editing\""}, "not a draft",
          new String[] {"\"credit\"", "\"cash\""}, "must be credit",
          new String[] {"\"FileGuid\":\"file-1\"", "\"FileGuid\":null"}, "receipt",
          new String[] {"\"AmountInclVatValue\":250", "\"AmountInclVatValue\":-250"}, "above zero",
          new String[] {"\"CurrencyKey\":\"DKK\"", "\"CurrencyKey\":\"EUR\""}, "highest amount 100",
          new String[] {"\"CurrencyKey\":\"DKK\"", "\"CurrencyKey\":\"USD\""}, "no highest amount",
          new String[] {"\"CurrencyKey\":\"DKK\"", "\"CurrencyKey\":null"}, "no highest amount");

  @BeforeAll
  static void startVendor() {
    VENDOR.start();
  }

  @AfterAll
  static void stopVendor() {
    VENDOR.stop();
  }

  @BeforeEach
  void resetVendor() {
    VENDOR.resetAll();
    VENDOR.stubFor(
        post(urlEqualTo("/oauth/token"))
            .willReturn(okJson("{\"access_token\":\"t\",\"expires_in\":3600}")));
  }

  @Test
  @TestSecurity(user = USER, roles = ROLE)
  void draftsAPurchaseAtTheLimitAndBooksIt() {
    String guid = vendorHolds(DRAFT);

    assertTrue(succeeds(CREATE, create("1000", REQUEST)).contains(guid));
    assertTrue(succeeds(BOOK, book(guid, "1000.00")).contains(guid));

    VENDOR.verify(1, postRequestedFor(urlEqualTo("/v1.2/999888/vouchers/purchase")));
    VENDOR.verify(
        1,
        postRequestedFor(urlEqualTo(VOUCHERS + guid + "/book"))
            .withRequestBody(equalToJson("{\"Timestamp\":\"00000000000017B7\"}")));
  }

  @Test
  @TestSecurity(user = USER, roles = ROLE)
  void refusesARequestOutsideTheRulesBeforeAnythingIsSent() {
    Map<String[], String> refused = new HashMap<>();
    refused.put(new String[] {"1000", "\"credit\"", "\"cash\""}, "must be credit");
    refused.put(new String[] {"1000", "\"PurchaseType\":\"credit\",", ""}, "must be credit");
    refused.put(new String[] {"1000", "\"FileGuid\":\"file-1\",", ""}, "receipt");
    refused.put(new String[] {"1000", "\"file-1\"", "\" \""}, "receipt");
    refused.put(new String[] {"1000", "\"Lines\"", "\"Line\""}, "must have lines");
    refused.put(new String[] {"1000", "\"Amount\":250", "\"Amount\":-250"}, "above zero");
    refused.put(new String[] {"1000", "\"Amount\":250", "\"Amount\":0"}, "above zero");
    refused.put(new String[] {"1000", "\"Amount\":250", "\"Sum\":250"}, "above zero");
    refused.put(new String[] {"1000.01", "", ""}, "highest amount 1000 DKK");
    refused.put(new String[] {"1000", "\"Amount\":250", "\"Amount\":250.01"}, "total 1000.01 is");
    refused.put(
        new String[] {"100.01", "{\"Purch", "{\"CurrencyKey\":\"EUR\",\"Purch"},
        "highest amount 100 EUR");
    refused.put(
        new String[] {"1", "{\"Purch", "{\"CurrencyKey\":\"USD\",\"Purch"}, "no highest amount");

    refused.forEach((change, reason) -> {
      String message = fails(CREATE, create(change[0], REQUEST.replace(change[1], change[2])));
      assertTrue(message.contains("HTTP 403") && message.contains(reason), message);
    });

    VENDOR.verify(0, anyRequestedFor(anyUrl()));
  }

  /** The caller's word is right and Dinero holds something else: the draft does not stay. */
  @Test
  @TestSecurity(user = USER, roles = ROLE)
  void removesACreatedDraftThatIsOutsideTheRules() {
    REFUSED_DRAFTS.forEach((change, reason) -> {
      String guid = vendorHolds(DRAFT.replace(change[0], change[1]));

      String message = fails(CREATE, create("1000", REQUEST));

      assertTrue(message.contains("HTTP 403") && message.contains(reason), message);
      assertTrue(message.contains("the draft was deleted"), message);
      VENDOR.verify(1, deleteRequestedFor(urlEqualTo(VOUCHERS + guid)));
      assertTrue(fails(BOOK, book(guid, "1000")).contains("same sign-in"));
    });
  }

  /** A draft may be changed in Dinero after it was created, so the rules are asked again. */
  @Test
  @TestSecurity(user = USER, roles = ROLE)
  void refusesToBookADraftThatIsOutsideTheRulesByNow() {
    Map<String[], String> changes = new HashMap<>(REFUSED_DRAFTS);
    changes.put(
        new String[] {"\"Type\":\"Total\",\"Total\":1000", "\"Type\":\"Total\",\"Total\":1000.01"},
        "highest amount 1000 DKK");
    changes.forEach((change, reason) -> {
      String guid = vendorHolds(DRAFT.replace(change[0], change[1]));
      recorded(guid, "create-purchase-voucher", USER, IntegrationWriteStatus.SUCCESS);
      String total = reason.contains("DKK") ? "1000.01" : "1000";

      String message = fails(BOOK, book(guid, total));

      assertTrue(message.contains("HTTP 403") && message.contains(reason), message);
      VENDOR.verify(0, postRequestedFor(urlEqualTo(VOUCHERS + guid + "/book")));
    });
  }

  @Test
  @TestSecurity(user = USER, roles = ROLE)
  void booksOnlyADraftThatTheSameSignInCreated() {
    String create = "create-purchase-voucher";
    String unknown = vendorHolds(DRAFT);
    String another = vendorHolds(DRAFT);
    recorded(another, create, "agent", IntegrationWriteStatus.SUCCESS);
    String failed = vendorHolds(DRAFT);
    recorded(failed, create, USER, IntegrationWriteStatus.FAILED);
    String otherOperation = vendorHolds(DRAFT);
    recorded(otherOperation, "create-invoice-draft", USER, IntegrationWriteStatus.SUCCESS);

    for (String guid : List.of(unknown, another, failed, otherOperation)) {
      String message = fails(BOOK, book(guid, "1000"));
      assertTrue(message.contains("HTTP 403") && message.contains("same sign-in"), message);
    }

    VENDOR.verify(0, anyRequestedFor(anyUrl()));
  }

  /** The rules are the role's, not the tools': a writer keeps the whole range it had. */
  @Test
  @TestSecurity(user = "agent", roles = "integration-writer")
  void aWriterIsNotBoundByTheRules() {
    String outside = DRAFT.replace("\"credit\"", "\"cash\"").replace("\"DKK\"", "\"USD\"");
    vendorHolds(outside);
    succeeds(CREATE, create("1000", "{\"PurchaseType\":\"cash\",\"Lines\":[{\"Amount\":1000}]}"));
    String another = vendorHolds(outside);
    recorded(another, "create-purchase-voucher", "someone-else", IntegrationWriteStatus.SUCCESS);

    succeeds(BOOK, book(another, "1000"));

    VENDOR.verify(1, postRequestedFor(urlEqualTo(VOUCHERS + another + "/book")));
  }

  @Test
  @TestSecurity(user = USER, roles = ROLE)
  void readsTheFileListTheLedgerAndPurchaseVouchers() {
    for (String path :
        List.of(
            "files",
            "entries",
            "entries/changes",
            "vouchers/purchase/0713954e-f3b0-4fb0-8b95-0dc0772d5ea0",
            "vouchers/purchase/fileguid/web0crmck5v0ndcx")) {
      VENDOR.stubFor(
          get(urlEqualTo("/v1/999888/" + path + "?a=b")).willReturn(okJson("[\"" + path + "\"]")));

      String answer =
          succeeds(
              "integration_get",
              Map.of("service", "dinero", "path", "v1/{organizationId}/" + path, "query", "a=b"));

      assertEquals("[\"" + path + "\"]", answer);
      VENDOR.verify(1, getRequestedFor(urlEqualTo("/v1/999888/" + path + "?a=b")));
    }
  }

  @Test
  @TestSecurity(user = USER, roles = ROLE)
  void readsNothingElse() {
    for (String path :
        List.of(
            "v1/organizations",
            "v1/{organizationId}/contacts",
            "v1/{organizationId}/invoices",
            "v1/{organizationId}/sales",
            "v1/{organizationId}/files/file-1",
            "v1/{organizationId}/vouchers/manuel/abc",
            "v1/{organizationId}/vouchers/purchase/creditnotes/abc",
            "v1/{organizationId}/2026/reports/saldo",
            "v1/{organizationId}/files/../contacts",
            "v1/{organizationId}/vouchers/purchase/..%2f..%2fcontacts",
            "v1/{organizationId}/files?a=b",
            "v1/{organizationId}/files\n",
            "x/v1/{organizationId}/files",
            "v2/{organizationId}/files",
            "v1/999888/files",
            "v1/{orgId}/files",
            "")) {
      String message = fails("integration_get", Map.of("service", "dinero", "path", path));
      assertTrue(message.contains("HTTP 403"), message);
    }
    String economic =
        fails(
            "integration_get", Map.of("service", "economic", "path", "v1/{organizationId}/files"));
    assertTrue(economic.contains("HTTP 403"), economic);

    VENDOR.verify(0, anyRequestedFor(anyUrl()));
  }

  @Test
  @TestSecurity(user = USER, roles = ROLE)
  void opensNoOtherWriteAndNoCount() {
    int refused = 0;
    for (Method method : IntegrationWriteMcpTool.class.getDeclaredMethods()) {
      Tool tool = method.getAnnotation(Tool.class);
      if (tool == null || Set.of(CREATE, BOOK).contains(tool.name())) {
        continue;
      }
      Map<String, Object> arguments = new HashMap<>();
      for (Parameter parameter : method.getParameters()) {
        arguments.put(parameter.getAnnotation(ToolArg.class).name(), "1");
      }
      try (McpStreamableTestClient client = McpAssured.newConnectedStreamableClient()) {
        client
            .when()
            .toolsCall(tool.name())
            .withArguments(arguments)
            .withErrorAssert(error ->
                assertTrue(error.message().contains("ForbiddenException"), error.message()))
            .send()
            .thenAssertResults();
      }
      refused++;
    }
    assertEquals(5, refused);

    given()
        .header("Idempotency-Key", "purchase-role")
        .multiPart(
            "file",
            "receipt.pdf",
            "%PDF-1.7".getBytes(StandardCharsets.US_ASCII),
            "application/pdf")
        .post("/api/integrations/dinero/files")
        .then()
        .statusCode(403);
    when().get("/api/counts").then().statusCode(403);
    when().get("/api/integrations/dinero/v1/999888/contacts").then().statusCode(403);

    VENDOR.verify(0, anyRequestedFor(anyUrl()));
  }

  /** The stand-in creates, returns, books and deletes this one voucher; its new guid. */
  private static String vendorHolds(String voucher) {
    String guid = UUID.randomUUID().toString();
    VENDOR.stubFor(
        post(urlEqualTo("/v1.2/999888/vouchers/purchase"))
            .willReturn(okJson("{\"Guid\":\"" + guid + "\"}")));
    VENDOR.stubFor(get(urlEqualTo(VOUCHERS + guid)).willReturn(okJson(voucher)));
    VENDOR.stubFor(post(urlEqualTo(VOUCHERS + guid + "/book")).willReturn(okJson("{}")));
    VENDOR.stubFor(delete(urlEqualTo(VOUCHERS + guid)).willReturn(okJson("{}")));
    return guid;
  }

  private static void recorded(
      String guid, String operation, String actor, IntegrationWriteStatus status) {
    QuarkusTransaction.requiringNew()
        .run(() -> {
          IntegrationWrite r = new IntegrationWrite();
          r.vendor = "dinero";
          r.operation = operation;
          r.idempotencyKey = "purchase-role-" + UUID.randomUUID();
          r.requestHash = "h";
          r.actor = actor;
          r.status = status;
          r.vendorId = guid;
          r.persist();
        });
  }

  private static Map<String, Object> create(String expectedTotal, String body) {
    return Map.of(
        "idempotency_key", "draft-" + UUID.randomUUID(),
        "expected_total", expectedTotal,
        "body", body);
  }

  private static Map<String, Object> book(String guid, String expectedTotal) {
    return Map.of(
        "idempotency_key", "book-" + UUID.randomUUID(),
        "expected_total", expectedTotal,
        "voucher_guid", guid);
  }

  private static String succeeds(String tool, Map<String, Object> arguments) {
    return call(tool, arguments, false);
  }

  private static String fails(String tool, Map<String, Object> arguments) {
    return call(tool, arguments, true);
  }

  private static String call(String tool, Map<String, Object> arguments, boolean error) {
    AtomicReference<String> text = new AtomicReference<>();
    try (McpStreamableTestClient client = McpAssured.newConnectedStreamableClient()) {
      client
          .when()
          .toolsCall(tool)
          .withArguments(arguments)
          .withAssert(response -> {
            String answer = response.content().get(0).asText().text();
            assertEquals(error, response.isError(), answer);
            text.set(answer);
          })
          .send()
          .thenAssertResults();
    }
    assertNotNull(text.get());
    return text.get();
  }
}
