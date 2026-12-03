package dk.manyfold.accounting.integrations.economic;

import dk.manyfold.accounting.integrations.ProxyResult;
import dk.manyfold.accounting.integrations.RateLimiter;
import dk.manyfold.accounting.integrations.VendorProxy;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Credential-injecting, host-pinned, read-only outbound half of the e-conomic passthrough
 * (ADR-0043). Pins the upstream host to the host of the configured base URL, injects the app's
 * {@code X-AppSecretToken} and the agreement's {@code X-AgreementGrantToken} server-side, caps the
 * rate (429) and the response size (502), and passes the caller's query through verbatim (e-conomic
 * pages with {@code skippages} and {@code pagesize}). Inert (503) until both tokens are present.
 *
 * <p>e-conomic has no writer and no write tool: the {@link
 * dk.manyfold.accounting.integrations.IntegrationGateway} forwards only GET and HEAD.
 *
 * <p>The rate limiter is this vendor's own bucket, separate from Dinero's, and like Dinero's it is
 * in-JVM: the cap holds per replica, which is one reason {@code accounting-mcp} runs one replica.
 */
@ApplicationScoped
public class EconomicProxyClient implements VendorProxy {

  /** The vendor key a caller names as {@code service}. */
  public static final String VENDOR = "economic";

  static final String APP_SECRET_HEADER = "X-AppSecretToken";
  static final String AGREEMENT_GRANT_HEADER = "X-AgreementGrantToken";

  private static final long CONNECT_TIMEOUT_SECONDS = 10;
  private static final long READ_TIMEOUT_SECONDS = 60;

  private final EconomicConfig config;
  private final RateLimiter rateLimiter;
  private final LongSupplier clock;
  private final String pinnedHost;
  private Client client;

  @Inject
  public EconomicProxyClient(EconomicConfig config) {
    this(config, System::currentTimeMillis);
  }

  /** Test seam: a caller-supplied clock keeps the rate cap testable without sleeping. */
  EconomicProxyClient(EconomicConfig config, LongSupplier clock) {
    this.config = config;
    this.clock = clock;
    this.rateLimiter = new RateLimiter(config.rateLimitPerMinute());
    this.pinnedHost = URI.create(config.baseUrl()).getHost();
  }

  @Override
  public String vendor() {
    return VENDOR;
  }

  @Override
  public ProxyResult forward(String method, String rawPath, String rawQuery) {
    Optional<String> appSecret = present(config.appSecretToken());
    Optional<String> agreementGrant = present(config.agreementGrantToken());
    if (appSecret.isEmpty() || agreementGrant.isEmpty()) {
      throw new WebApplicationException("e-conomic integration not configured", 503);
    }
    if (!rateLimiter.tryAcquire(clock.getAsLong())) {
      throw new WebApplicationException("rate limit exceeded", 429);
    }

    URI target = buildTarget(rawPath, rawQuery);

    try (Response upstream =
        client()
            .target(target)
            .request()
            .header(APP_SECRET_HEADER, appSecret.get())
            .header(AGREEMENT_GRANT_HEADER, agreementGrant.get())
            .header("Accept", MediaType.APPLICATION_JSON)
            .method(method)) {
      byte[] body = readCapped(upstream);
      return new ProxyResult(upstream.getStatus(), upstream.getMediaType(), body);
    } catch (ProcessingException e) {
      // Connection refused, a timeout, a TLS failure: the upstream gave no answer to relay.
      throw new WebApplicationException("e-conomic upstream unreachable", e, 502);
    }
  }

  /**
   * Append the client-supplied path to the fixed base URL. The client may supply only a path, never
   * a scheme or an authority, so the upstream host cannot change. The traversal check runs on the
   * raw path and again on the decoded one, so an escaped dot or slash ({@code %2e}, {@code %2f})
   * cannot smuggle a {@code ..} segment past it.
   */
  URI buildTarget(String rawPath, String rawQuery) {
    String path = rawPath == null ? "" : rawPath;
    if (path.startsWith("/")
        || path.startsWith("\\")
        || path.contains("://")
        || path.contains("..")) {
      throw new WebApplicationException("invalid upstream path", 400);
    }

    String base = config.baseUrl();
    if (base.endsWith("/")) {
      base = base.substring(0, base.length() - 1);
    }
    String url = base + "/" + path + (rawQuery == null || rawQuery.isBlank() ? "" : "?" + rawQuery);

    URI target;
    try {
      target = URI.create(url);
    } catch (IllegalArgumentException e) {
      throw new WebApplicationException("invalid upstream path", e, 400);
    }
    if (target.getHost() == null || !target.getHost().equalsIgnoreCase(pinnedHost)) {
      throw new WebApplicationException("upstream host not allowed", 400);
    }
    String decoded = target.getPath();
    if (decoded == null || decoded.contains("\\")) {
      throw new WebApplicationException("invalid upstream path", 400);
    }
    for (String segment : decoded.split("/", -1)) {
      if (".".equals(segment) || "..".equals(segment)) {
        throw new WebApplicationException("invalid upstream path", 400);
      }
    }
    return target;
  }

  private byte[] readCapped(Response upstream) {
    long cap = config.maxResponseBytes();
    try (InputStream in = upstream.readEntity(InputStream.class)) {
      if (in == null) {
        return new byte[0];
      }
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[8192];
      long total = 0;
      for (int n = in.read(buf); n != -1; n = in.read(buf)) {
        total += n;
        if (total > cap) {
          throw new WebApplicationException("upstream response too large", 502);
        }
        out.write(buf, 0, n);
      }
      return out.toByteArray();
    } catch (IOException e) {
      throw new WebApplicationException("upstream read failed", e, 502);
    }
  }

  /** The HTTP client, built on the first call, so an inert service never opens one. */
  private synchronized Client client() {
    if (client == null) {
      client =
          ClientBuilder.newBuilder()
              .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
              .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
              .build();
    }
    return client;
  }

  @PreDestroy
  synchronized void close() {
    if (client != null) {
      client.close();
    }
  }

  private static Optional<String> present(Optional<String> value) {
    return value.filter(v -> !v.isBlank());
  }
}
