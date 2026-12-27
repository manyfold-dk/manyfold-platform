package dk.manyfold.accounting.integrations.mcp;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import dk.manyfold.accounting.integrations.ProxyResult;
import io.quarkiverse.mcp.server.BlobResourceContents;
import io.quarkiverse.mcp.server.Content;
import io.quarkiverse.mcp.server.ImageContent;
import jakarta.ws.rs.core.MediaType;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;

/** What the vendor says about a body, against what the bytes are. */
class UpstreamContentTest {

  private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16};
  private static final byte[] PLAIN_PDF = "%PDF-1.4 only ASCII".getBytes(StandardCharsets.US_ASCII);
  private static final byte[] UNKNOWN = {'I', 'I', '*', 0, (byte) 0xC3, (byte) 0x28};

  private static Content content(String type, byte[] body) {
    MediaType declared = type == null ? null : MediaType.valueOf(type);
    return UpstreamContent.of("dinero", "v1/x", new ProxyResult(200, declared, body));
  }

  private static void assertFile(String expectedType, byte[] expected, Content actual) {
    BlobResourceContents resource = actual.asResource().resource().asBlob();
    assertEquals(expectedType, resource.mimeType());
    assertArrayEquals(expected, Base64.getDecoder().decode(resource.blob()));
  }

  private static void assertText(String expected, Content actual) {
    assertEquals(expected, actual.asText().text());
  }

  @Test
  void textStaysText() {
    String json = "{\"Name\":\"K\u00f8b\"}";
    byte[] utf8 = json.getBytes(StandardCharsets.UTF_8);
    assertText(json, content("application/json; charset=utf-8", utf8));
    assertText(json, content("application/problem+json", utf8));
    assertText(json, content("text/csv", utf8));
    assertText(json, content(null, utf8));
    assertText("", content("application/json", new byte[0]));
    assertText("", content(null, null));
  }

  @Test
  void textIsReadInTheCharsetTheVendorNames() {
    assertText(
        "K\u00f8b",
        content("text/csv; charset=iso-8859-1", "K\u00f8b".getBytes(StandardCharsets.ISO_8859_1)));
    assertText(
        "K\u00f8b",
        content("text/csv; charset=no-such", "K\u00f8b".getBytes(StandardCharsets.UTF_8)));
  }

  /** The signature wins over a vendor that names no type, a general one or a wrong one. */
  @Test
  void aFileIsRecognisedWhateverTheVendorCallsIt() {
    for (String declared :
        new String[] {null, "application/json", "application/octet-stream", "image/jpg"}) {
      ImageContent picture = content(declared, JPEG).asImage();
      assertEquals("image/jpeg", picture.mimeType());
      assertArrayEquals(JPEG, Base64.getDecoder().decode(picture.data()));
    }
    assertFile("application/pdf", PLAIN_PDF, content("application/json", PLAIN_PDF));
    assertFile("application/pdf", PLAIN_PDF, content(null, PLAIN_PDF));
  }

  @Test
  void anUnknownFileKeepsItsBytesAndTheVendorsType() {
    assertFile("image/tiff", UNKNOWN, content("image/tiff", UNKNOWN));
    assertFile("application/octet-stream", UNKNOWN, content(null, UNKNOWN));
    assertFile("application/octet-stream", UNKNOWN, content("application/json", UNKNOWN));
  }
}
