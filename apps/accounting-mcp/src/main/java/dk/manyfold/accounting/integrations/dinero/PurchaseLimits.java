package dk.manyfold.accounting.integrations.dinero;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The highest total of one purchase per currency. Per currency, because Dinero gives a voucher's
 * total in the voucher's own currency and no rate with it: one number for all would let a EUR
 * purchase through at several times the DKK limit.
 */
public record PurchaseLimits(Map<String, BigDecimal> byCurrency) {

  /** No currency has a limit, so no purchase is within one. */
  static final PurchaseLimits NONE = new PurchaseLimits(Map.of());

  private static final Pattern ENTRY = Pattern.compile("([A-Z]{3})=(\\d{1,9}(?:\\.\\d{1,2})?)");

  public PurchaseLimits {
    byCurrency = Map.copyOf(byCurrency);
  }

  /** Parses {@code DKK=1000,EUR=100}. The configuration finds this method by its signature. */
  public static PurchaseLimits parse(CharSequence value) {
    Map<String, BigDecimal> limits = new HashMap<>();
    for (String part : value.toString().split(",", -1)) {
      Matcher entry = ENTRY.matcher(part.trim());
      if (!entry.matches() || limits.put(entry.group(1), new BigDecimal(entry.group(2))) != null) {
        throw new IllegalArgumentException(
            "expected each currency once, as in DKK=1000,EUR=100, but got: " + value);
      }
    }
    return new PurchaseLimits(limits);
  }

  /** The limit of {@code currency}; empty when it has none. */
  Optional<BigDecimal> forCurrency(String currency) {
    return Optional.ofNullable(currency).map(byCurrency::get);
  }
}
