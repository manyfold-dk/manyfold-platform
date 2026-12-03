package dk.manyfold.accounting.integrations.economic;

import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static dk.manyfold.accounting.integrations.economic.EconomicTestConfig.AGREEMENT_GRANT;
import static dk.manyfold.accounting.integrations.economic.EconomicTestConfig.APP_SECRET;
import static dk.manyfold.accounting.integrations.economic.EconomicTestConfig.PUBLIC_BASE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.tomakehurst.wiremock.WireMockServer;
import dk.manyfold.accounting.integrations.ProxyResult;
import jakarta.ws.rs.WebApplicationException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The e-conomic read proxy against a local WireMock, never the live API: token injection, the
 * pinned host, the inert 503, the rate (429) and size (502) caps, and the verbatim query.
 */
class EconomicProxyClientTest {

  private WireMockServer wireMock;
  private final List<EconomicProxyClient> opened = new ArrayList<>();

  @BeforeEach
  void startWireMock() {
    wireMock = new WireMockServer(wireMockConfig().dynamicPort());
    wireMock.start();
  }

  @AfterEach
  void stop() {
    opened.forEach(EconomicTestConfig::close);
    wireMock.stop();
  }

  private EconomicProxyClient client(EconomicConfig config) {
    EconomicProxyClient c = EconomicTestConfig.client(config);
    opened.add(c);
    return c;
  }

  private EconomicProxyClient configured() {
    return client(EconomicTestConfig.configured(wireMock.baseUrl()));
  }

  private static int statusOf(Runnable r) {
    try {
      r.run();
      return 0;
    } catch (WebApplicationException e) {
      return e.getResponse().getStatus();
    }
  }

  @Test
  void injectsBothTokensAsHeaders() {
    wireMock.stubFor(get(urlEqualTo("/accounts")).willReturn(okJson("{\"collection\":[]}")));

    ProxyResult res = configured().forward("GET", "accounts", null);

    assertEquals(200, res.status());
    assertEquals("{\"collection\":[]}", new String(res.body(), StandardCharsets.UTF_8));
    wireMock.verify(
        1,
        getRequestedFor(urlEqualTo("/accounts"))
            .withHeader("X-AppSecretToken", equalTo(APP_SECRET))
            .withHeader("X-AgreementGrantToken", equalTo(AGREEMENT_GRANT))
            .withHeader("Accept", equalTo("application/json"))
            .withHeader("Authorization", absent()));
  }

  /**
   * Every log record the call produces, at every level and from every logger -- the proxy, the HTTP
   * client, WireMock -- is free of both token values, also on a rejected call.
   */
  @Test
  void keepsBothTokensOutOfTheLog() {
    wireMock.stubFor(
        get(urlEqualTo("/accounts?skippages=0&pagesize=100")).willReturn(okJson("{}")));
    wireMock.stubFor(get(urlEqualTo("/entries")).willReturn(ok("x".repeat(2048))));
    EconomicProxyClient client = configured();

    List<String> lines = new ArrayList<>();
    Handler capture =
        new Handler() {
          private final SimpleFormatter formatter = new SimpleFormatter();

          @Override
          public void publish(LogRecord logRecord) {
            lines.add(formatter.format(logRecord));
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    capture.setLevel(Level.ALL);
    Logger root = Logger.getLogger("");
    Level before = root.getLevel();
    root.addHandler(capture);
    root.setLevel(Level.ALL);
    try {
      Logger.getLogger(EconomicProxyClientTest.class.getName()).info("capture-check");
      assertEquals(200, client.forward("GET", "accounts", "skippages=0&pagesize=100").status());
      assertEquals(502, statusOf(() -> client.forward("GET", "entries", null)));
      assertEquals(400, statusOf(() -> client.forward("GET", "http://evil.example/x", null)));
    } finally {
      root.removeHandler(capture);
      root.setLevel(before);
    }

    wireMock.verify(
        1,
        getRequestedFor(urlEqualTo("/accounts?skippages=0&pagesize=100"))
            .withHeader("X-AppSecretToken", equalTo(APP_SECRET))
            .withHeader("X-AgreementGrantToken", equalTo(AGREEMENT_GRANT)));
    assertTrue(
        lines.stream().anyMatch(l -> l.contains("capture-check")), "the capture saw no record");
    for (String line : lines) {
      assertFalse(line.contains(APP_SECRET), "app secret token in a log line: " + line);
      assertFalse(line.contains(AGREEMENT_GRANT), "agreement grant token in a log line: " + line);
    }
  }

  @Test
  void pinsThePublicApiHost() {
    URI t = client(EconomicTestConfig.configured(PUBLIC_BASE)).buildTarget("accounts", null);

    assertEquals("https://restapi.e-conomic.com/accounts", t.toString());
    assertEquals("restapi.e-conomic.com", t.getHost());
  }

  @Test
  void keepsTheHostPinnedWhenThePathCarriesAnAtSign() {
    URI t =
        client(EconomicTestConfig.configured(PUBLIC_BASE)).buildTarget("evil.example@x/y", null);

    assertEquals("restapi.e-conomic.com", t.getHost());
  }

  @Test
  void rejectsASchemeAnAuthorityOrATraversalInThePath() {
    EconomicProxyClient client = client(EconomicTestConfig.configured(PUBLIC_BASE));

    assertEquals(400, statusOf(() -> client.buildTarget("http://evil.example/x", null)));
    assertEquals(400, statusOf(() -> client.buildTarget("//evil.example/x", null)));
    assertEquals(400, statusOf(() -> client.buildTarget("/evil.example/x", null)));
    assertEquals(400, statusOf(() -> client.buildTarget("\\\\evil.example\\x", null)));
    assertEquals(400, statusOf(() -> client.buildTarget("../../secret", null)));
    assertEquals(400, statusOf(() -> client.buildTarget("accounts/{year}", null)));
  }

  /**
   * An escaped dot or slash decodes to a {@code ..} or {@code .} segment upstream; it is refused
   * before any request leaves, like the plain form.
   */
  @Test
  void rejectsAnEncodedTraversalBeforeAnyRequest() {
    EconomicProxyClient client = configured();

    for (String path :
        List.of(
            "accounts/%2e%2e/self",
            "accounts/.%2e/self",
            "accounts/%2E%2E/self",
            "%2e%2e/self",
            "accounts%2f..%2fself",
            "accounts/%2e/self",
            "accounts/%5c..%5cself")) {
      assertEquals(400, statusOf(() -> client.forward("GET", path, null)), path);
    }
    wireMock.verify(0, anyRequestedFor(anyUrl()));
  }

  @Test
  void acceptsADotInsideASegment() {
    wireMock.stubFor(get(urlEqualTo("/accounts/1.5")).willReturn(okJson("{}")));

    assertEquals(200, configured().forward("GET", "accounts/1.5", null).status());
  }

  @Test
  void isInertWhileEitherTokenIsBlankOrAbsent() {
    String base = wireMock.baseUrl();
    List<EconomicConfig> inert =
        List.of(
            EconomicTestConfig.of(base, "", AGREEMENT_GRANT, 1024, 1000),
            EconomicTestConfig.of(base, APP_SECRET, "", 1024, 1000),
            EconomicTestConfig.of(base, "  ", AGREEMENT_GRANT, 1024, 1000),
            EconomicTestConfig.of(base, null, AGREEMENT_GRANT, 1024, 1000),
            EconomicTestConfig.of(base, APP_SECRET, null, 1024, 1000),
            EconomicTestConfig.of(base, null, null, 1024, 1000));

    for (EconomicConfig config : inert) {
      EconomicProxyClient client = client(config);
      assertEquals(503, statusOf(() -> client.forward("GET", "accounts", null)));
      assertEquals(503, statusOf(() -> client.forward("HEAD", "accounts", null)));
    }
    wireMock.verify(0, anyRequestedFor(anyUrl()));
  }

  @Test
  void capsTheRateWithinTheWindow() {
    wireMock.stubFor(get(urlEqualTo("/accounts")).willReturn(okJson("{}")));
    AtomicLong now = new AtomicLong(1_000_000L);
    EconomicProxyClient client =
        new EconomicProxyClient(
            EconomicTestConfig.of(wireMock.baseUrl(), APP_SECRET, AGREEMENT_GRANT, 1024, 2),
            now::get);
    opened.add(client);

    assertEquals(200, client.forward("GET", "accounts", null).status());
    assertEquals(200, client.forward("GET", "accounts", null).status());
    assertEquals(429, statusOf(() -> client.forward("GET", "accounts", null)));
    wireMock.verify(2, getRequestedFor(urlEqualTo("/accounts")));

    now.addAndGet(60_000L);
    assertEquals(200, client.forward("GET", "accounts", null).status());
  }

  @Test
  void answers502ForAResponseOverTheCap() {
    wireMock.stubFor(get(urlEqualTo("/accounts")).willReturn(ok("x".repeat(1025))));

    assertEquals(502, statusOf(() -> configured().forward("GET", "accounts", null)));
  }

  @Test
  void returnsAResponseAtTheCap() {
    wireMock.stubFor(get(urlEqualTo("/accounts")).willReturn(ok("x".repeat(1024))));

    assertEquals(1024, configured().forward("GET", "accounts", null).body().length);
  }

  @Test
  void passesTheQueryThroughVerbatim() {
    String query = "skippages=2&pagesize=100&filter=name%24like%3AA%20B";
    wireMock.stubFor(
        get(urlEqualTo("/accounting-years/2024/entries?" + query)).willReturn(okJson("{}")));

    ProxyResult res = configured().forward("GET", "accounting-years/2024/entries", query);

    assertEquals(200, res.status());
    wireMock.verify(1, getRequestedFor(urlEqualTo("/accounting-years/2024/entries?" + query)));
  }

  @Test
  void relaysAnUpstreamErrorStatusAsItIs() {
    wireMock.stubFor(
        get(urlEqualTo("/accounts/999"))
            .willReturn(
                com.github.tomakehurst.wiremock.client.WireMock.status(404)
                    .withBody("{\"message\":\"not found\"}")));

    assertEquals(404, configured().forward("GET", "accounts/999", null).status());
  }

  @Test
  void answers502WhenTheUpstreamIsUnreachable() {
    String base = wireMock.baseUrl();
    wireMock.stop();

    EconomicProxyClient client = client(EconomicTestConfig.configured(base));

    assertEquals(502, statusOf(() -> client.forward("GET", "accounts", null)));
  }
}
