package dk.manyfold.accounting.counts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dk.manyfold.accounting.counts.Counts.Count;
import dk.manyfold.accounting.counts.Counts.Reason;
import dk.manyfold.accounting.counts.Counts.WindowedCount;
import dk.manyfold.accounting.integrations.ProxyResult;
import dk.manyfold.accounting.integrations.dinero.DineroProxyClient;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Reads the two numbers of {@code GET /api/counts} from Dinero, one vendor request each, and keeps
 * them: a count for {@link #COUNT_TTL}, a failure for {@link #FAILURE_TTL}. A caller that polls
 * therefore costs the vendor's shared rate limit next to nothing. An expired count is never served
 * in place of a failure.
 */
@ApplicationScoped
public class AccountingCounts {

  static final Duration COUNT_TTL = Duration.ofMinutes(15);
  static final Duration FAILURE_TTL = Duration.ofMinutes(1);

  static final String INVOICES_PATH = "v1/{organizationId}/invoices";

  /** Booked and not fully paid. One item a page: the total stands in the pagination block. */
  static final String INVOICES_QUERY = "statusFilter=Booked,Overdue&fields=Status&pageSize=1";

  static final String FILES_PATH = "v1/{organizationId}/files";
  static final int FILES_PAGE_SIZE = 1000;

  private static final Logger LOG = Logger.getLogger(AccountingCounts.class);
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final DateTimeFormatter VENDOR_DATE =
      DateTimeFormatter.ofPattern("yyyy/MM/dd").withZone(ZoneOffset.UTC);

  private final DineroProxyClient dinero;
  private final int windowDays;
  private final Supplier<Instant> clock;

  private Count invoices;
  private Count receipts;

  @Inject
  public AccountingCounts(
      DineroProxyClient dinero,
      @ConfigProperty(name = "accounting.counts.receipt-window-days") int windowDays) {
    this(dinero, windowDays, Instant::now);
  }

  /** Test seam: a caller-supplied clock keeps the cache testable without sleeping. */
  AccountingCounts(DineroProxyClient dinero, int windowDays, Supplier<Instant> clock) {
    this.dinero = dinero;
    this.windowDays = windowDays;
    this.clock = clock;
  }

  /** Both numbers, from the cache where it still holds. Callers wait for a read in progress. */
  public synchronized Counts current() {
    if (windowDays < 1) {
      throw new IllegalStateException("accounting.counts.receipt-window-days must be 1 or more");
    }
    if (expired(invoices)) {
      invoices = read("unpaid invoices", INVOICES_PATH, INVOICES_QUERY, AccountingCounts::total);
    }
    if (expired(receipts)) {
      String uploadedAfter = VENDOR_DATE.format(clock.get().minus(windowDays, ChronoUnit.DAYS));
      String query =
          "fileStatus=Unused&uploadedAfter=" + uploadedAfter + "&pageSize=" + FILES_PAGE_SIZE;
      receipts = read("receipts without voucher", FILES_PATH, query, AccountingCounts::length);
    }
    return new Counts(
        invoices,
        new WindowedCount(receipts.count(), receipts.asOf(), receipts.reason(), windowDays));
  }

  private boolean expired(Count cached) {
    if (cached == null) {
      return true;
    }
    Duration ttl = cached.count() == null ? FAILURE_TTL : COUNT_TTL;
    return !clock.get().isBefore(cached.asOf().plus(ttl));
  }

  private Count read(String what, String path, String query, Function<JsonNode, Integer> counter) {
    Integer count = null;
    Reason reason = Reason.VENDOR_UNAVAILABLE;
    try {
      ProxyResult result = dinero.forward("GET", path, query);
      if (result.status() == 200) {
        count = counter.apply(JSON.readTree(result.body()));
      } else if (result.status() == 429) {
        reason = Reason.RATE_LIMITED;
      }
      if (count == null) {
        LOG.warnf("Could not count %s: no usable answer, HTTP %d", what, result.status());
      }
    } catch (WebApplicationException e) {
      reason = reason(e.getResponse().getStatus());
      LOG.warnf("Could not count %s: %s", what, e.getMessage());
    } catch (IOException | RuntimeException e) {
      // The class only: a parser's message quotes the vendor's answer.
      LOG.warnf("Could not count %s: %s", what, e.getClass().getName());
    }
    return new Count(
        count, clock.get().truncatedTo(ChronoUnit.SECONDS), count == null ? reason : null);
  }

  /** The proxy's own refusals: 503 without credentials, 429 from our rate limit. */
  private static Reason reason(int proxyStatus) {
    return switch (proxyStatus) {
      case 503 -> Reason.NOT_CONFIGURED;
      case 429 -> Reason.RATE_LIMITED;
      default -> Reason.VENDOR_UNAVAILABLE;
    };
  }

  /** The filtered total of a paged list. Despite its name the vendor's field honours the filter. */
  private static Integer total(JsonNode answer) {
    JsonNode total = answer.path("Pagination").path("ResultWithoutFilter");
    return total.isInt() && total.intValue() >= 0 ? total.intValue() : null;
  }

  /** The length of a list without a total; a full page may hide more, so it is not a count. */
  private static Integer length(JsonNode answer) {
    return answer.isArray() && answer.size() < FILES_PAGE_SIZE ? answer.size() : null;
  }
}
