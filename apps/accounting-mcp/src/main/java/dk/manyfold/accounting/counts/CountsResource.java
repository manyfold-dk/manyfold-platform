package dk.manyfold.accounting.counts;

import dk.manyfold.accounting.integrations.IntegrationAudit;
import dk.manyfold.accounting.integrations.dinero.DineroProxyClient;
import dk.manyfold.accounting.security.IdentityResolver;
import io.smallrye.common.annotation.Blocking;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;

/**
 * {@code GET /api/counts}: two numbers for a status screen, behind a role of its own ({@link
 * IdentityResolver#ACCOUNTING_COUNTS_READER}) that opens nothing else. It does not go through the
 * {@link dk.manyfold.accounting.integrations.IntegrationGateway}, whose role would open every read.
 * Every call that reaches it is audited, also one that this gate refuses.
 */
@Path("/api/counts")
public class CountsResource {

  private final IdentityResolver identity;
  private final IntegrationAudit audit;
  private final AccountingCounts counts;

  @Inject
  public CountsResource(
      IdentityResolver identity, IntegrationAudit audit, AccountingCounts counts) {
    this.identity = identity;
    this.audit = audit;
    this.counts = counts;
  }

  /** 200 also when a number could not be read: that number is then {@code null} with a reason. */
  @GET
  @Produces(MediaType.APPLICATION_JSON)
  @Blocking
  public Counts get() {
    long startNanos = System.nanoTime();
    int status = 500;
    try {
      identity.requireAccountingCountsReader();
      Counts current = counts.current();
      status = 200;
      return current;
    } catch (WebApplicationException e) {
      status = e.getResponse().getStatus();
      throw e;
    } finally {
      audit.record(
          DineroProxyClient.VENDOR,
          identity.auditSubject(),
          "GET",
          "api/counts",
          status,
          0,
          (System.nanoTime() - startNanos) / 1_000_000);
    }
  }
}
