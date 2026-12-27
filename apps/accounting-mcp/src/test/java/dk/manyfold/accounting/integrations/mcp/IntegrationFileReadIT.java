package dk.manyfold.accounting.integrations.mcp;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static io.restassured.RestAssured.when;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.github.tomakehurst.wiremock.WireMockServer;
import io.quarkiverse.mcp.server.BlobResourceContents;
import io.quarkiverse.mcp.server.Content;
import io.quarkiverse.mcp.server.ImageContent;
import io.quarkiverse.mcp.server.test.McpAssured;
import io.quarkiverse.mcp.server.test.McpAssured.McpStreamableTestClient;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A file read through the real front doors, from a stand-in vendor: the client gets the bytes the
 * vendor sent, all of them, with the content type.
 */
@QuarkusTest
@TestSecurity(user = "reader", roles = "integration-reader")
class IntegrationFileReadIT {

  private static final String FILE = "v1/{organizationId}/files/file-1";
  private static final WireMockServer VENDOR = new WireMockServer(8091);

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

  /** A file of every byte value after its signature, so any text decoding on the way damages it. */
  private static byte[] file(String signature) {
    byte[] head = signature.getBytes(StandardCharsets.ISO_8859_1);
    byte[] content = new byte[head.length + 256];
    System.arraycopy(head, 0, content, 0, head.length);
    for (int i = 0; i < 256; i++) {
      content[head.length + i] = (byte) i;
    }
    return content;
  }

  private static void vendorSends(byte[] body, String contentType) {
    VENDOR.stubFor(
        get(urlEqualTo("/v1/999888/files/file-1"))
            .willReturn(aResponse().withHeader("Content-Type", contentType).withBody(body)));
  }

  private static Content read(String path) {
    AtomicReference<Content> content = new AtomicReference<>();
    try (McpStreamableTestClient client = McpAssured.newConnectedStreamableClient()) {
      client
          .when()
          .toolsCall("integration_get")
          .withArguments(Map.of("service", "dinero", "path", path))
          .withAssert(response -> {
            assertFalse(response.isError());
            assertEquals(1, response.content().size());
            content.set(response.content().get(0));
          })
          .send()
          .thenAssertResults();
    }
    return content.get();
  }

  @Test
  void aPdfComesBackWholeAsAnEmbeddedResource() {
    byte[] pdf = file("%PDF-1.7\n");
    vendorSends(pdf, "application/pdf");

    BlobResourceContents resource = read(FILE).asResource().resource().asBlob();

    assertArrayEquals(pdf, Base64.getDecoder().decode(resource.blob()));
    assertEquals("application/pdf", resource.mimeType());
    // The caller's own words, percent-encoded: the organisation id stays on the server.
    assertEquals("accounting://dinero/v1/%7BorganizationId%7D/files/file-1", resource.uri());
    // The header a byte-exact download from the vendor was proved with.
    VENDOR.verify(
        1,
        getRequestedFor(urlEqualTo("/v1/999888/files/file-1"))
            .withHeader("Accept", equalTo("*/*")));
  }

  @Test
  void aPictureComesBackWholeAsImageContent() {
    byte[] png = file("\u0089PNG\r\n\u001a\n");
    vendorSends(png, "image/png");

    ImageContent image = read(FILE).asImage();

    assertArrayEquals(png, Base64.getDecoder().decode(image.data()));
    assertEquals("image/png", image.mimeType());
  }

  @Test
  void everyOtherReadStillAsksForJson() {
    VENDOR.stubFor(get(urlEqualTo("/v1/999888/files")).willReturn(okJson("[]")));

    assertEquals("[]", read("v1/{organizationId}/files").asText().text());

    VENDOR.verify(
        1,
        getRequestedFor(urlEqualTo("/v1/999888/files"))
            .withHeader("Accept", equalTo("application/json")));
  }

  @Test
  void theRestPassthroughReturnsTheSameBytes() {
    byte[] pdf = file("%PDF-1.7\n");
    vendorSends(pdf, "application/pdf");

    byte[] body =
        when()
            .get("/api/integrations/dinero/v1/999888/files/file-1")
            .then()
            .statusCode(200)
            .contentType("application/pdf")
            .extract()
            .asByteArray();

    assertArrayEquals(pdf, body);
  }
}
