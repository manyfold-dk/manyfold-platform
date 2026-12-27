package dk.manyfold.accounting.integrations;

import java.util.Optional;

/** The content type of a receipt file by its first bytes, whatever a caller or a vendor claims. */
public final class FileSignature {

  private FileSignature() {}

  /** PDF, PNG or JPEG; empty for anything else. */
  public static Optional<String> contentType(byte[] content) {
    if (startsWith(content, 0x25, 0x50, 0x44, 0x46)) {
      return Optional.of("application/pdf");
    }
    if (startsWith(content, 0x89, 0x50, 0x4E, 0x47)) {
      return Optional.of("image/png");
    }
    if (startsWith(content, 0xFF, 0xD8, 0xFF)) {
      return Optional.of("image/jpeg");
    }
    return Optional.empty();
  }

  private static boolean startsWith(byte[] content, int... prefix) {
    if (content == null || content.length < prefix.length) {
      return false;
    }
    for (int i = 0; i < prefix.length; i++) {
      if ((content[i] & 0xFF) != prefix[i]) {
        return false;
      }
    }
    return true;
  }
}
