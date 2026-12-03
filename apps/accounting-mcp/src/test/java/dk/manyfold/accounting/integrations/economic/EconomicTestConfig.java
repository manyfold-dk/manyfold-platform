package dk.manyfold.accounting.integrations.economic;

import java.util.Optional;

/** Test helper: hand-built {@link EconomicConfig} instances for the e-conomic tests. */
public final class EconomicTestConfig {

  /** The public API host the production default pins. */
  public static final String PUBLIC_BASE = "https://restapi.e-conomic.com";

  /** Fake token values, distinctive so that a leak into a log line or an audit line is found. */
  public static final String APP_SECRET = "test-app-secret-7f3c";

  public static final String AGREEMENT_GRANT = "test-agreement-grant-9d21";

  private EconomicTestConfig() {}

  public static EconomicConfig of(
      String base, String appSecret, String agreementGrant, long maxBytes, int ratePerMinute) {
    return new EconomicConfig() {
      @Override
      public String baseUrl() {
        return base;
      }

      @Override
      public Optional<String> appSecretToken() {
        return Optional.ofNullable(appSecret);
      }

      @Override
      public Optional<String> agreementGrantToken() {
        return Optional.ofNullable(agreementGrant);
      }

      @Override
      public long maxResponseBytes() {
        return maxBytes;
      }

      @Override
      public int rateLimitPerMinute() {
        return ratePerMinute;
      }
    };
  }

  /** Both tokens set, a 1 KiB response cap and a rate cap no test reaches by accident. */
  public static EconomicConfig configured(String base) {
    return of(base, APP_SECRET, AGREEMENT_GRANT, 1024, 1000);
  }

  /** A client for {@code config} with a clock that never moves, so the rate window never slides. */
  public static EconomicProxyClient client(EconomicConfig config) {
    return new EconomicProxyClient(config, () -> 1_000_000L);
  }

  /** Close the HTTP client a test's {@link #client} opened. */
  public static void close(EconomicProxyClient client) {
    client.close();
  }
}
