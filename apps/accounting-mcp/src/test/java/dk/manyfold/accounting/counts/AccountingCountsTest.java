package dk.manyfold.accounting.counts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.fasterxml.jackson.databind.ObjectMapper;
import dk.manyfold.accounting.counts.Counts.Reason;
import dk.manyfold.accounting.integrations.ProxyResult;
import dk.manyfold.accounting.integrations.dinero.DineroProxyClient;
import dk.manyfold.accounting.integrations.dinero.DineroTestConfig;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/** The numbers, the reasons a number is missing, and the cache, against a stand-in vendor. */
class AccountingCountsTest {

  private static final String THREE_UNPAID =
      "{\"Collection\":[{\"Status\":\"Booked\"}],"
          + "\"Pagination\":{\"PageSize\":1,\"Result\":1,\"ResultWithoutFilter\":3,\"Page\":0}}";
  private static final String TWO_FILES = "[{\"Name\":\"a.pdf\"},{\"Name\":\"b.pdf\"}]";

  private final Vendor vendor = new Vendor();
  private volatile Instant now = Instant.parse("2026-03-01T10:00:00.123456Z");
  private final AccountingCounts counts = counts(90);

  /** Answers the two reads as the test says, and keeps what was asked. */
  static class Vendor extends DineroProxyClient {
    Supplier<ProxyResult> invoices = () -> answer(200, THREE_UNPAID);
    Supplier<ProxyResult> files = () -> answer(200, TWO_FILES);
    final List<String> asked = new CopyOnWriteArrayList<>();

    Vendor() {
      super(DineroTestConfig.configured(), null, null, null);
    }

    @Override
    public ProxyResult forward(String method, String path, String query) {
      asked.add(method + " " + path + "?" + query);
      return path.endsWith("/invoices") ? invoices.get() : files.get();
    }
  }

  /** Reads on the caller's thread, so that each test is one sequence. */
  private AccountingCounts counts(int windowDays) {
    return new AccountingCounts(
        vendor, windowDays, () -> now, Duration.ofSeconds(1), Runnable::run);
  }

  private static ProxyResult answer(int status, String body) {
    return new ProxyResult(
        status, MediaType.APPLICATION_JSON_TYPE, body.getBytes(StandardCharsets.UTF_8));
  }

  private static Supplier<ProxyResult> refusal(int status) {
    return () -> {
      throw new WebApplicationException("refused", status);
    };
  }

  @Test
  void countsBothWithOneReadEach() {
    Counts answer = counts.current();

    assertEquals(3, answer.unpaidInvoices().count());
    assertNull(answer.unpaidInvoices().reason());
    assertEquals(Instant.parse("2026-03-01T10:00:00Z"), answer.unpaidInvoices().asOf());
    assertEquals(2, answer.receiptsWithoutVoucher().count());
    assertNull(answer.receiptsWithoutVoucher().reason());
    assertEquals(90, answer.receiptsWithoutVoucher().windowDays());
    assertEquals(
        List.of(
            "GET v1/{organizationId}/invoices"
                + "?statusFilter=Booked,Overdue&fields=Status&pageSize=1",
            "GET v1/{organizationId}/files"
                + "?fileStatus=Unused&uploadedAfter=2025/12/01&pageSize=1000"),
        vendor.asked);
  }

  @Test
  void aMeasuredZeroIsZero() {
    vendor.invoices = () -> answer(200, "{\"Pagination\":{\"ResultWithoutFilter\":0}}");
    vendor.files = () -> answer(200, "[]");

    Counts answer = counts.current();

    assertEquals(0, answer.unpaidInvoices().count());
    assertNull(answer.unpaidInvoices().reason());
    assertEquals(0, answer.receiptsWithoutVoucher().count());
    assertNull(answer.receiptsWithoutVoucher().reason());
  }

  @Test
  void aNumberThatCouldNotBeReadIsNullWithItsReason() {
    assertUnread(Reason.NOT_CONFIGURED, refusal(503));
    assertUnread(Reason.RATE_LIMITED, refusal(429));
    assertUnread(Reason.RATE_LIMITED, () -> answer(429, "{}"));
    assertUnread(Reason.VENDOR_UNAVAILABLE, refusal(502));
    assertUnread(Reason.VENDOR_UNAVAILABLE, () -> answer(503, "{}"));
    assertUnread(Reason.VENDOR_UNAVAILABLE, () -> answer(401, "{}"));
    assertUnread(
        Reason.VENDOR_UNAVAILABLE,
        () -> {
          throw new ProcessingException("timeout");
        });
    // Answers of 200 that hold no count.
    for (String body :
        List.of("", "null", "{}", "<html>", "{\"Pagination\":{\"ResultWithoutFilter\":null}}")) {
      assertUnread(Reason.VENDOR_UNAVAILABLE, () -> answer(200, body));
    }
  }

  private void assertUnread(Reason reason, Supplier<ProxyResult> vendorAnswer) {
    vendor.invoices = vendorAnswer;
    vendor.files = vendorAnswer;

    Counts answer = counts(90).current();

    assertNull(answer.unpaidInvoices().count());
    assertEquals(reason, answer.unpaidInvoices().reason());
    assertNull(answer.receiptsWithoutVoucher().count());
    assertEquals(reason, answer.receiptsWithoutVoucher().reason());
    assertEquals(90, answer.receiptsWithoutVoucher().windowDays());
  }

  /** A full page may hide more receipts behind it: 1000 would be a floor, not a count. */
  @Test
  void aFullPageOfReceiptsIsNotACount() {
    vendor.files = () -> answer(200, "[" + "1,".repeat(999) + "1]");

    assertNull(counts.current().receiptsWithoutVoucher().count());
  }

  @Test
  void oneFailureLeavesTheOtherNumber() {
    vendor.files = refusal(502);

    Counts answer = counts.current();

    assertEquals(3, answer.unpaidInvoices().count());
    assertNull(answer.receiptsWithoutVoucher().count());
  }

  @Test
  void aCountIsKeptFor15Minutes() {
    Counts first = counts.current();
    now = now.plus(Duration.ofMinutes(14));
    assertEquals(first, counts.current());
    assertEquals(2, vendor.asked.size());

    now = now.plus(Duration.ofMinutes(1));
    assertEquals(Instant.parse("2026-03-01T10:15:00Z"), counts.current().unpaidInvoices().asOf());
    assertEquals(4, vendor.asked.size());
  }

  @Test
  void aFailureIsKeptForOneMinuteAndNeverHidesBehindAnOldCount() {
    counts.current();
    vendor.invoices = refusal(502);
    now = now.plus(Duration.ofMinutes(15));
    assertNull(counts.current().unpaidInvoices().count());
    assertEquals(4, vendor.asked.size());

    now = now.plus(Duration.ofSeconds(59));
    counts.current();
    assertEquals(4, vendor.asked.size());

    vendor.invoices = () -> answer(200, THREE_UNPAID);
    now = now.plus(Duration.ofSeconds(1));
    assertEquals(3, counts.current().unpaidInvoices().count());
    assertEquals(5, vendor.asked.size(), "only the failed number is read again");
  }

  /**
   * A vendor that accepts the read and does not answer: each call returns after its patience, with
   * the number that is known; no second read starts; and the late answer is there afterwards.
   */
  @Test
  void aHangingVendorHoldsUpNoCallAndIsAskedOnce() {
    CountDownLatch vendorAnswers = new CountDownLatch(1);
    vendor.invoices =
        () -> {
          try {
            vendorAnswers.await();
          } catch (InterruptedException e) {
            throw new IllegalStateException(e);
          }
          return answer(200, THREE_UNPAID);
        };
    AccountingCounts async =
        new AccountingCounts(
            vendor, 90, () -> now, Duration.ofMillis(500), Thread::startVirtualThread);

    for (int call = 0; call < 2; call++) {
      Counts answer = assertTimeoutPreemptively(Duration.ofSeconds(5), async::current);
      assertNull(answer.unpaidInvoices().count());
      assertEquals(Reason.VENDOR_UNAVAILABLE, answer.unpaidInvoices().reason());
      assertEquals(2, answer.receiptsWithoutVoucher().count());
    }
    assertEquals(2, vendor.asked.size());

    vendorAnswers.countDown();
    assertEquals(3, async.current().unpaidInvoices().count());
    assertEquals(2, vendor.asked.size());
  }

  /** The names a reader of the answer depends on. */
  @Test
  void theReasonsHaveTheirAgreedNames() throws Exception {
    assertEquals(
        "[\"not-configured\",\"rate-limited\",\"vendor-unavailable\"]",
        new ObjectMapper().writeValueAsString(Reason.values()));
  }

  @Test
  void aWindowBelowOneDayIsRefused() {
    AccountingCounts misconfigured = counts(0);

    assertThrows(IllegalStateException.class, misconfigured::current);
  }
}
