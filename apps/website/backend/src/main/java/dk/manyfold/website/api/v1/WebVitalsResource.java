package dk.manyfold.website.api.v1;

import java.util.List;

import jakarta.inject.Inject;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import io.smallrye.mutiny.Uni;

import dk.manyfold.website.api.v1.model.WebVitalEntry;
import dk.manyfold.website.api.v1.model.WebVitalsBatch;
import dk.manyfold.website.metrics.SenderLimit;
import dk.manyfold.website.metrics.WebVitalsMetrics;
import dk.manyfold.website.metrics.WebVitalsStore;

import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SocketAddress;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;
import org.jboss.logging.Logger;

/** REST endpoint for receiving Web Vital metrics from the frontend. */
@Path("/api/v1/metrics/vitals")
@Tag(name = "Metrics", description = "Frontend metrics collection")
public class WebVitalsResource {

	private static final Logger LOG = Logger.getLogger(WebVitalsResource.class);

	private static final int RETRY_AFTER_SECONDS = 60;

	@Inject
	private WebVitalsMetrics metrics;
	@Inject
	private WebVitalsStore store;
	@Inject
	private SenderLimit senderLimit;

	@POST
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "Submit Web Vitals", description = "Receives batched Web Vital metrics from the frontend")
	@APIResponse(responseCode = "204", description = "Metrics recorded successfully")
	@APIResponse(responseCode = "400", description = "Invalid request body")
	@APIResponse(responseCode = "429", description = "The sender has reached the limit of this minute")
	public Uni<Response> submitVitals(
			@Valid @NotNull WebVitalsBatch batch,
			@Context HttpServerRequest request) {
		int received = batch.entries().size();
		LOG.debugf("Received %d Web Vital entries", received);

		if (!senderLimit.admits(
				connectionAddress(request),
				request.headers().getAll("X-Forwarded-For"),
				received)) {
			metrics.countDropped(WebVitalsMetrics.DROPPED_BY_LIMIT, received);
			return Uni.createFrom().item(Response.status(Response.Status.TOO_MANY_REQUESTS)
					.header(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS)
					.build());
		}

		record(batch.entries());

		return Uni.createFrom().item(Response.noContent().build());
	}

	/** Null when the connection has no address, as after it was closed. */
	private static String connectionAddress(HttpServerRequest request) {
		SocketAddress address = request.remoteAddress();
		return address == null ? null : address.hostAddress();
	}

	/**
	 * Entries that cannot be recorded are counted, the first is logged; the others
	 * stay.
	 */
	private void record(List<WebVitalEntry> entries) {
		int failed = 0;
		RuntimeException firstFailure = null;
		for (var entry : entries) {
			try {
				metrics.record(entry);
				store.add(entry);
			} catch (RuntimeException e) {
				failed++;
				firstFailure = firstFailure == null ? e : firstFailure;
			}
		}
		if (failed > 0) {
			// The log comes first, so that it does not depend on the counter.
			LOG.errorf(firstFailure, "%d of %d Web Vital entries not recorded", failed, entries.size());
			metrics.countDropped(WebVitalsMetrics.DROPPED_BY_ERROR, failed);
		}
	}

	@GET
	@Path("/recent")
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "Recent web vitals", description = "Returns recent recorded web vitals")
	@APIResponse(responseCode = "200", description = "Recent entries returned")
	public List<WebVitalEntry> getRecentVitals(
			@QueryParam("limit") @DefaultValue("50") int limit) {
		return List.copyOf(store.getRecent(limit));
	}
}
