package dk.manyfold.website.health;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import dk.manyfold.website.health.RemediationAttempts.Attempt;

import io.fabric8.kubernetes.client.KubernetesClient;
import org.jboss.logging.Logger;

/** Service for automated remediation of known platform issues. */
@ApplicationScoped
public class RemediationService {

	private static final Logger LOG = Logger.getLogger(RemediationService.class);

	/** Minimum time between remediation attempts for the same resource. */
	private static final Duration COOLDOWN = Duration.ofMinutes(5);

	/** Maximum number of remediation attempts per resource in an hour. */
	private static final int MAX_ATTEMPTS = 3;

	/**
	 * The attempts of the last hour that this replica made, by resource.
	 * {@link RemediationAttempts} has them too, with the other replica's; these
	 * hold the limits when Redis is down, replaced or back again. An attempt is
	 * reserved under the map's per-key lock before the action runs, so two
	 * concurrent requests cannot both pass the cooldown; the lists are immutable so
	 * readers never see one mid-update.
	 */
	private final Map<String, List<Attempt>> ownAttempts = new ConcurrentHashMap<>();

	private final KubernetesClient kubernetesClient;

	private final RemediationAttempts sharedAttempts;

	/** Result of a remediation action. */
	public record RemediationResult(
			boolean success,
			String action,
			String resource,
			String message) {
	}

	/** A recorded remediation action. */
	public record RemediationRecord(
			Instant timestamp,
			String action,
			String namespace,
			String resource,
			boolean success,
			String message) {
	}

	@Inject
	public RemediationService(KubernetesClient kubernetesClient, RemediationAttempts sharedAttempts) {
		this.kubernetesClient = kubernetesClient;
		this.sharedAttempts = sharedAttempts;
	}

	/**
	 * Attempts to restart a pod by deleting it (letting the controller recreate
	 * it).
	 *
	 * @param namespace
	 *            the pod namespace
	 * @param podName
	 *            the pod name
	 * @return the result of the remediation attempt
	 */
	public RemediationResult restartPod(String namespace, String podName) {
		String resourceKey = namespace + "/" + podName;

		Optional<Attempt> attempt = reserveAttempt(resourceKey);
		if (attempt.isEmpty()) {
			String msg = "Pod restart blocked by cooldown or max attempts reached";
			LOG.infof("Remediation blocked for %s: %s", resourceKey, msg);
			return new RemediationResult(false, "restart_pod", resourceKey, msg);
		}

		try {
			// Delete the pod - the deployment/replicaset controller will recreate it
			boolean deleted = !kubernetesClient.pods()
					.inNamespace(namespace)
					.withName(podName)
					.delete()
					.isEmpty();

			if (deleted) {
				String msg = "Pod deleted successfully, controller will recreate it";
				LOG.infof("Remediation successful for %s: %s", resourceKey, msg);
				return new RemediationResult(true, "restart_pod", resourceKey, msg);
			} else {
				releaseAttempt(attempt.get());
				String msg = "Pod not found or already deleted";
				LOG.warnf("Remediation failed for %s: %s", resourceKey, msg);
				return new RemediationResult(false, "restart_pod", resourceKey, msg);
			}
		} catch (Exception e) {
			releaseAttempt(attempt.get());
			String msg = "Failed to delete pod: " + e.getMessage();
			LOG.errorf(e, "Remediation error for %s", resourceKey);
			return new RemediationResult(false, "restart_pod", resourceKey, msg);
		}
	}

	/**
	 * Scales a deployment to trigger a rolling restart.
	 *
	 * @param namespace
	 *            the deployment namespace
	 * @param deploymentName
	 *            the deployment name
	 * @return the result of the remediation attempt
	 */
	public RemediationResult rolloutRestartDeployment(String namespace, String deploymentName) {
		String resourceKey = namespace + "/deployment/" + deploymentName;

		Optional<Attempt> attempt = reserveAttempt(resourceKey);
		if (attempt.isEmpty()) {
			String msg = "Deployment restart blocked by cooldown or max attempts";
			LOG.infof("Remediation blocked for %s: %s", resourceKey, msg);
			return new RemediationResult(false, "rollout_restart", resourceKey, msg);
		}

		try {
			// Trigger a rollout restart by patching the deployment
			kubernetesClient.apps().deployments()
					.inNamespace(namespace)
					.withName(deploymentName)
					.rolling()
					.restart();

			String msg = "Rollout restart initiated";
			LOG.infof("Remediation successful for %s: %s", resourceKey, msg);
			return new RemediationResult(true, "rollout_restart", resourceKey, msg);
		} catch (Exception e) {
			releaseAttempt(attempt.get());
			String msg = "Failed to restart deployment: " + e.getMessage();
			LOG.errorf(e, "Remediation error for %s", resourceKey);
			return new RemediationResult(false, "rollout_restart", resourceKey, msg);
		}
	}

	/**
	 * Returns the count of recent remediation attempts across all resources, made
	 * by either backend replica. When Redis gives no answer, only this replica's
	 * own are counted.
	 *
	 * @return count of remediations in the last hour
	 */
	public int getRecentRemediationCount() {
		Instant now = Instant.now();
		Set<String> recent = new HashSet<>();
		ownAttempts.values().stream()
				.flatMap(List::stream)
				.filter(attempt -> isRecent(attempt, now))
				.forEach(attempt -> recent.add(attempt.member()));
		try {
			recent.addAll(sharedAttempts.recent(now));
		} catch (Exception e) {
			LOG.warnf("Remediation summary without the shared attempts: %s", e.getMessage());
		}
		return recent.size();
	}

	/**
	 * Reserves an attempt for the resource if the cooldown and the hourly limit
	 * allow one. This replica's own attempts and the shared ones must both allow
	 * it.
	 *
	 * <p>
	 * Without an answer from Redis this replica's own attempts decide alone, so an
	 * operator can still restart something while Redis is down, Redis included. The
	 * limits then hold for each replica by itself.
	 *
	 * @return the reserved attempt, or empty when blocked
	 */
	Optional<Attempt> reserveAttempt(String resourceKey) {
		Attempt attempt = Attempt.on(resourceKey, Instant.now());
		if (!reserveOwn(attempt)) {
			return Optional.empty();
		}
		try {
			if (!sharedAttempts.reserve(attempt, COOLDOWN, MAX_ATTEMPTS)) {
				releaseOwn(attempt);
				return Optional.empty();
			}
		} catch (Exception e) {
			LOG.warnf("Shared remediation attempts unavailable, this replica's own decide for %s: %s",
					resourceKey, e.getMessage());
		}
		return Optional.of(attempt);
	}

	/**
	 * Returns a reserved attempt whose action did not happen, so a failed or missed
	 * restart does not hold the cooldown.
	 */
	void releaseAttempt(Attempt attempt) {
		releaseOwn(attempt);
		try {
			sharedAttempts.release(attempt);
		} catch (Exception e) {
			LOG.warnf("Could not release the shared attempt on %s, its cooldown may stand: %s",
					attempt.resource(), e.getMessage());
		}
	}

	/** The check and the reservation are one step under the map's per-key lock. */
	private boolean reserveOwn(Attempt attempt) {
		boolean[] reserved = new boolean[1];
		ownAttempts.compute(attempt.resource(), (resource, attempts) -> {
			List<Attempt> recent = new ArrayList<>(attempts != null ? attempts : List.of());
			recent.removeIf(earlier -> !isRecent(earlier, attempt.time()));
			reserved[0] = recent.size() < MAX_ATTEMPTS && recent.stream()
					.allMatch(earlier -> earlier.time().plus(COOLDOWN).isBefore(attempt.time()));
			if (reserved[0]) {
				recent.add(attempt);
			}
			return List.copyOf(recent);
		});
		return reserved[0];
	}

	private void releaseOwn(Attempt attempt) {
		ownAttempts.computeIfPresent(attempt.resource(), (resource, attempts) -> attempts.stream()
				.filter(other -> !other.equals(attempt)).toList());
	}

	private static boolean isRecent(Attempt attempt, Instant now) {
		return attempt.time().isAfter(now.minus(RemediationAttempts.WINDOW));
	}
}
