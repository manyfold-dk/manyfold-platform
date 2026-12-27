package dk.manyfold.accounting.integrations.dinero;

import com.fasterxml.jackson.databind.JsonNode;
import dk.manyfold.accounting.integrations.GuardrailException;
import dk.manyfold.accounting.integrations.model.IntegrationWrite;
import dk.manyfold.accounting.security.IdentityResolver;
import dk.manyfold.accounting.security.IdentityResolver.Profile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.math.BigDecimal;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Everything the {@link IdentityResolver#ACCOUNTING_PURCHASE_BOOKER} role may do, for a program
 * that books receipts by itself. It reads the file list, the ledger and purchase vouchers, creates
 * a purchase draft and books a draft. The service holds it to these rules, so a fault in the
 * program cannot go past them:
 *
 * <ul>
 *   <li>a credit purchase only: a cash purchase also books the payment from a bank account
 *   <li>a purchase with its receipt attached
 *   <li>a total of at most the limit of its currency ({@link PurchaseBookerConfig#maxTotals()}), on
 *       lines that each add to it: a negative line would let larger amounts pass under a small
 *       total
 *   <li>a booking only of a draft that the same subject created through this service
 * </ul>
 *
 * <p>The rules read the live draft at Dinero, not the caller's word for it. A caller that also
 * holds {@code integration-writer} is not bound by them, so never give both roles to the program.
 */
@ApplicationScoped
public class PurchaseBooker implements PurchaseRules {

  static final String CREATE = "create-purchase-voucher";
  static final String BOOK = "book-purchase-voucher";

  /**
   * The reads, as the caller writes them: with the organisation placeholder, without a query. An id
   * cannot carry a character that a path gives a meaning, so no other call hides behind one.
   */
  private static final Pattern READS =
      Pattern.compile(
          "v1/\\{organizationId}/(?:files|entries|entries/changes"
              + "|vouchers/purchase/(?:fileguid/)?[A-Za-z0-9-]{1,100})");

  private static final String DEFAULT_CURRENCY = "DKK";

  private final IdentityResolver identity;
  private final PurchaseLimits limits;

  @Inject
  public PurchaseBooker(IdentityResolver identity, PurchaseBookerConfig config) {
    this.identity = identity;
    this.limits = config.maxTotals().orElse(PurchaseLimits.NONE);
  }

  /** Whether the role opens this read. */
  public static boolean mayRead(String vendor, String path) {
    return DineroWriter.VENDOR.equals(vendor) && path != null && READS.matcher(path).matches();
  }

  /** Whether the role opens this write; the rules then apply to it. */
  public static boolean mayWrite(String vendor, String operation) {
    return DineroWriter.VENDOR.equals(vendor) && Set.of(CREATE, BOOK).contains(operation);
  }

  /** The rules for the current caller: none for {@code integration-writer}, these for the rest. */
  public PurchaseRules forCaller() {
    return identity.current().roles().contains(IdentityResolver.INTEGRATION_WRITER)
        ? PurchaseRules.NONE
        : this;
  }

  @Override
  public void checkRequest(JsonNode body, BigDecimal expectedTotal) {
    String currency = DineroWriter.text(body, "CurrencyKey");
    check(body, "Amount", currency == null ? DEFAULT_CURRENCY : currency, expectedTotal);
  }

  @Override
  public void checkOwner(String voucherGuid) {
    Profile caller = identity.current();
    if (!IntegrationWrite.succeeded(DineroWriter.VENDOR, CREATE, voucherGuid, caller.sub())) {
      throw refused("only a draft that the same sign-in created here can be booked");
    }
  }

  @Override
  public void checkDraft(JsonNode draft, BigDecimal total) {
    if (!"Draft".equalsIgnoreCase(DineroWriter.text(draft, "Status"))) {
      throw refused("the voucher is not a draft");
    }
    check(draft, "AmountInclVatValue", DineroWriter.text(draft, "CurrencyKey"), total);
  }

  private void check(JsonNode purchase, String lineAmount, String currency, BigDecimal total) {
    if (!"credit".equalsIgnoreCase(DineroWriter.text(purchase, "PurchaseType"))) {
      throw refused("PurchaseType must be credit");
    }
    String file = DineroWriter.text(purchase, "FileGuid");
    if (file == null || file.isBlank()) {
      throw refused("the receipt must be attached (FileGuid)");
    }
    JsonNode lines = purchase.get("Lines");
    if (lines == null || !lines.isArray() || lines.isEmpty()) {
      throw refused("the purchase must have lines");
    }
    BigDecimal sum = BigDecimal.ZERO;
    for (JsonNode line : lines) {
      BigDecimal amount = DineroWriter.decimal(line, lineAmount);
      if (amount == null || amount.signum() <= 0) {
        throw refused("every line must have an amount above zero");
      }
      sum = sum.add(amount);
    }
    BigDecimal limit =
        limits
            .forCurrency(currency)
            .orElseThrow(() -> refused("no highest amount is set for the purchase's currency"));
    BigDecimal highest = total.max(sum); // a request's total is only what the caller expects
    if (highest.compareTo(limit) > 0) {
      throw refused(
          "the total "
              + highest.toPlainString()
              + " is above the highest amount "
              + limit.toPlainString()
              + " "
              + currency);
    }
  }

  private static GuardrailException refused(String reason) {
    return new GuardrailException(
        IdentityResolver.ACCOUNTING_PURCHASE_BOOKER + " role: " + reason, 403);
  }
}
