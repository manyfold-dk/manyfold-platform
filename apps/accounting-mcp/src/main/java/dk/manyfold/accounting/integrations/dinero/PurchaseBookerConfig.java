package dk.manyfold.accounting.integrations.dinero;

import io.smallrye.config.ConfigMapping;
import java.util.Optional;

/** Configuration of the purchase role ({@link PurchaseBooker}). */
@SuppressWarnings("PMD.ImplicitFunctionalInterface") // settings, not a function
@ConfigMapping(prefix = "accounting.purchase-booker")
public interface PurchaseBookerConfig {

  /**
   * The highest total of one purchase per currency, e.g. {@code DKK=1000,EUR=100}. A currency
   * without an entry is refused, so the role can draft and book nothing while this is blank. A
   * malformed value stops the start of the service.
   */
  Optional<PurchaseLimits> maxTotals();
}
