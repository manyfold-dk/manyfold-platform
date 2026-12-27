package dk.manyfold.accounting.integrations.mcp;

import dk.manyfold.accounting.integrations.FileSignature;
import dk.manyfold.accounting.integrations.ProxyResult;
import io.quarkiverse.mcp.server.BlobResourceContents;
import io.quarkiverse.mcp.server.Content;
import io.quarkiverse.mcp.server.EmbeddedResource;
import io.quarkiverse.mcp.server.ImageContent;
import io.quarkiverse.mcp.server.TextContent;
import jakarta.ws.rs.core.MediaType;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * An upstream answer as MCP content. Text stays text. A file comes back whole: its exact bytes in
 * base64 with its content type, a PNG, JPEG, GIF or WebP as image content and any other file as an
 * embedded resource. Decoding a file as text would replace every byte sequence that is not valid
 * text, and nothing could restore it.
 */
final class UpstreamContent {

  /** The picture types MCP clients show as image content; another picture is a plain file. */
  private static final Set<String> IMAGES =
      Set.of("image/png", "image/jpeg", "image/gif", "image/webp");

  private UpstreamContent() {}

  static Content of(String service, String path, ProxyResult result) {
    byte[] body = result.body() == null ? new byte[0] : result.body();
    if (body.length == 0) {
      return new TextContent("");
    }
    MediaType declared = result.contentType();
    Optional<String> signature = FileSignature.contentType(body);
    if (signature.isEmpty() && (declared == null || isTextual(declared))) {
      Optional<String> text = decode(body, charset(declared));
      if (text.isPresent()) {
        return new TextContent(text.get());
      }
    }
    String type = signature.orElseGet(() -> declaredFileType(declared));
    String base64 = Base64.getEncoder().encodeToString(body);
    return IMAGES.contains(type)
        ? new ImageContent(base64, type)
        : new EmbeddedResource(new BlobResourceContents(uri(service, path), base64, type));
  }

  /** The vendor's type; a text type on bytes that are no text says nothing about the file. */
  private static String declaredFileType(MediaType declared) {
    return declared == null || isTextual(declared)
        ? MediaType.APPLICATION_OCTET_STREAM
        : (declared.getType() + "/" + declared.getSubtype()).toLowerCase(Locale.ROOT);
  }

  private static boolean isTextual(MediaType type) {
    String subtype = type.getSubtype().toLowerCase(Locale.ROOT);
    return "text".equalsIgnoreCase(type.getType())
        || "json".equals(subtype)
        || "xml".equals(subtype)
        || subtype.endsWith("+json")
        || subtype.endsWith("+xml");
  }

  /** The text, or empty when the bytes are not valid in {@code charset}: never a damaged text. */
  private static Optional<String> decode(byte[] body, Charset charset) {
    try {
      return Optional.of(charset.newDecoder().decode(ByteBuffer.wrap(body)).toString());
    } catch (CharacterCodingException e) {
      return Optional.empty();
    }
  }

  private static Charset charset(MediaType declared) {
    String name =
        declared == null ? null : declared.getParameters().get(MediaType.CHARSET_PARAMETER);
    try {
      return name == null ? StandardCharsets.UTF_8 : Charset.forName(name);
    } catch (IllegalArgumentException e) { // an unknown or malformed charset name
      return StandardCharsets.UTF_8;
    }
  }

  /** Names the file by what the caller asked for, so the organisation id is never in it. */
  private static String uri(String service, String path) {
    try {
      return new URI("accounting", service, "/" + path, null).toASCIIString();
    } catch (URISyntaxException e) {
      return "accounting:file";
    }
  }
}
