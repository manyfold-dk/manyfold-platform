package dk.manyfold.accounting.integrations.economic;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import java.util.Optional;

/**
 * Configuration for the read-only e-conomic passthrough (ADR-0043). The two token values are read
 * from the environment ({@code ECONOMIC_*}) and never live in Git: in production from the Secret
 * {@code economic-credentials}, in local development from the environment of the dev process.
 *
 * <p>A blank or absent {@code appSecretToken} or {@code agreementGrantToken} keeps the integration
 * inert (503), so the service starts and ships dark until both tokens are present.
 */
@ConfigMapping(prefix = "accounting.integrations.economic")
public interface EconomicConfig {

  /** e-conomic REST API base URL; its host is hard-pinned by the proxy. */
  @WithDefault("https://restapi.e-conomic.com")
  String baseUrl();

  /** The app's secret token, sent as {@code X-AppSecretToken}. Blank means inert. */
  Optional<String> appSecretToken();

  /** The agreement's grant token, sent as {@code X-AgreementGrantToken}. Blank means inert. */
  Optional<String> agreementGrantToken();

  /** Hard cap on a single upstream response we buffer and return, in bytes. */
  @WithDefault("10485760")
  long maxResponseBytes();

  /**
   * Sliding-window rate cap across all callers, in requests per minute. A conservative cap of our
   * own: it is not derived from e-conomic's limit, which the vendor enforces independently.
   */
  @WithDefault("30")
  int rateLimitPerMinute();
}
