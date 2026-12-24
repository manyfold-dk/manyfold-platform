package dk.manyfold.accounting.counts;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;

/**
 * The answer of {@code GET /api/counts}: two numbers, and nothing that names a document or a party.
 *
 * @param unpaidInvoices booked sales invoices that are not fully paid
 * @param receiptsWithoutVoucher receipts uploaded in the window that no voucher uses yet
 */
public record Counts(Count unpaidInvoices, WindowedCount receiptsWithoutVoucher) {

  /**
   * One number.
   *
   * @param count the vendor's number, or {@code null} when it could not be read; never a stand-in 0
   * @param asOf when the read ended or was given up, in whole seconds: the age of the number, or of
   *     the failure
   * @param reason {@code null} with a count, else why there is none
   */
  public record Count(Integer count, Instant asOf, Reason reason) {}

  /** As {@link Count}, over the last {@code windowDays} days. */
  public record WindowedCount(Integer count, Instant asOf, Reason reason, int windowDays) {}

  /** Why a number could not be read. */
  public enum Reason {
    /** The vendor credentials are absent. */
    @JsonProperty("not-configured")
    NOT_CONFIGURED,
    /** Our own rate limit or the vendor's refused the read. */
    @JsonProperty("rate-limited")
    RATE_LIMITED,
    /** The vendor gave no usable answer. */
    @JsonProperty("vendor-unavailable")
    VENDOR_UNAVAILABLE
  }
}
