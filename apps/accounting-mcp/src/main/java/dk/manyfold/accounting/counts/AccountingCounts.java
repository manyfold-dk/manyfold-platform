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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.Supplier;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Reads the two numbers of {@code GET /api/counts} from Dinero, one vendor request each, and keeps
 * them: a count for {@link #COUNT_TTL}, a failure for {@link #FAILURE_TTL}. A caller that polls
 * therefore costs the vendor's shared rate limit next to nothing. An expired count is never served
 * in place of a failure.
 *
 * <p>A read runs apart from the call that starts it, at most one per number. A call waits for it no
 * longer than {@link #PATIENCE}, then answers without that number; the read goes on, and a later
 * call finds its result. So a vendor that hangs holds up neither the callers nor their threads.
 */
@ApplicationScoped
public class AccountingCounts {

  static final Duration COUNT_TTL = Duration.ofMinutes(15);
  static final Duration FAILURE_TTL = Duration.ofMinutes(1);

  /** How long one call waits for the vendor, for both numbers together. */
  static final Duration PATIENCE = Duration.ofSeconds(6);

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

  private final Duration patience;
  private final Executor executor;

  private CompletableFuture<Count> invoices;
  private CompletableFuture<Count> receipts;

  @Inject
  public AccountingCounts(
      DineroProxyClient dinero,
      @ConfigProperty(name = "accounting.counts.receipt-window-days") int windowDays) {
    this(dinero, windowDays, Instant::now, PATIENCE, Thread::startVirtualThread);
  }

  /** Test seam: the clock, the patience and where a read runs. */
  AccountingCounts(
      DineroProxyClient dinero,
      int windowDays,
      Supplier<Instant> clock,
      Duration patience,
      Executor executor) {
    this.dinero = dinero;
    this.windowDays = windowDays;
    this.clock = clock;
    this.patience = patience;
    this.executor = executor;
  }

  /** Both numbers, from the cache where it still holds. */
  public Counts current() {
    if (windowDays < 1) {
      throw new IllegalStateException("accounting.counts.receipt-window-days must be 1 or more");
    }
    long deadline = System.nanoTime() + patience.toNanos();
    CompletableFuture<Count> invoiceRead;
    CompletableFuture<Count> receiptRead;
    synchronized (this) {
      invoices = latest(invoices, this::readInvoices);
      receipts = latest(receipts, this::readReceipts);
      invoiceRead = invoices;
      receiptRead = receipts;
    }
    Count invoiceCount = await(invoiceRead, deadline);
    Count receiptCount = await(receiptRead, deadline);
    return new Counts(
        invoiceCount,
        new WindowedCount(
            receiptCount.count(), receiptCount.asOf(), receiptCount.reason(), windowDays));
  }

  /** The given read while it runs or its result still holds, else a new one. */
  private CompletableFuture<Count> latest(CompletableFuture<Count> read, Supplier<Count> reader) {
    boolean usable =
        read != null
            && !read.isCompletedExceptionally()
            && (!read.isDone() || !expired(read.join()));
    return usable ? read : CompletableFuture.supplyAsync(reader, executor);
  }

  private boolean expired(Count cached) {
    Duration ttl = cached.count() == null ? FAILURE_TTL : COUNT_TTL;
    return !clock.get().isBefore(cached.asOf().plus(ttl));
  }

  private Count await(CompletableFuture<Count> read, long deadline) {
    try {
      return read.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (ExecutionException | TimeoutException e) {
      LOG.debug("No result within the patience of one call", e);
    }
    return result(null, Reason.VENDOR_UNAVAILABLE);
  }

  private Count readInvoices() {
    return read("unpaid invoices", INVOICES_PATH, INVOICES_QUERY, AccountingCounts::total);
  }

  private Count readReceipts() {
    String uploadedAfter = VENDOR_DATE.format(clock.get().minus(windowDays, ChronoUnit.DAYS));
    String query =
        "fileStatus=Unused&uploadedAfter=" + uploadedAfter + "&pageSize=" + FILES_PAGE_SIZE;
    return read("receipts without voucher", FILES_PATH, query, AccountingCounts::length);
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
    return result(count, count == null ? reason : null);
  }

  private Count result(Integer count, Reason reason) {
    return new Count(count, clock.get().truncatedTo(ChronoUnit.SECONDS), reason);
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
