package dk.manyfold.website.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import dk.manyfold.website.health.RemediationAttempts.Attempt;

import org.junit.jupiter.api.Test;

class RemediationCooldownTest {

	private static final String KEY = "website/deployment/website-backend";

	/** The Redis both replicas share. */
	private final StandInKeys redis = new StandInKeys();

	private final RemediationService service = replica();

	private final RemediationService otherReplica = replica();

	private RemediationService replica() {
		return new RemediationService(null, new RemediationAttempts(redis.dataSource()));
	}

	@Test
	void aSecondAttemptInsideTheCooldownIsBlocked() {
		assertThat(service.reserveAttempt(KEY)).isPresent();
		assertThat(service.reserveAttempt(KEY)).isEmpty();
	}

	@Test
	void concurrentRequestsReserveOneAttempt() throws Exception {
		int threads = 16;
		CountDownLatch start = new CountDownLatch(1);
		try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
			List<Future<Optional<Attempt>>> results = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				results.add(pool.submit(() -> {
					start.await();
					return service.reserveAttempt(KEY);
				}));
			}
			start.countDown();
			int reserved = 0;
			for (Future<Optional<Attempt>> result : results) {
				if (result.get().isPresent()) {
					reserved++;
				}
			}
			assertThat(reserved).isEqualTo(1);
			assertThat(service.getRecentRemediationCount()).isEqualTo(1);
		}
	}

	@Test
	void aReleasedAttemptDoesNotHoldTheCooldown() {
		Attempt attempt = service.reserveAttempt(KEY).orElseThrow();
		service.releaseAttempt(attempt);
		assertThat(service.getRecentRemediationCount()).isZero();
		assertThat(service.reserveAttempt(KEY)).isPresent();
	}

	/** The health page's request can reach the replica that did not act (#531). */
	@Test
	void anActionByOneReplicaIsInTheOthersSummary() {
		assertThat(service.reserveAttempt(KEY)).isPresent();

		assertThat(otherReplica.getRecentRemediationCount()).isEqualTo(1);
		assertThat(service.getRecentRemediationCount()).isEqualTo(1);
	}

	/** A lease hand-over does not reset the cooldown. */
	@Test
	void anActionByOneReplicaHoldsTheOthersCooldown() {
		assertThat(service.reserveAttempt(KEY)).isPresent();

		assertThat(otherReplica.reserveAttempt(KEY)).isEmpty();
	}

	/** An operator can restart something while Redis is down, once per cooldown. */
	@Test
	void withoutRedisTheReplicasOwnMemoryDecides() {
		redis.goDown();

		Attempt attempt = service.reserveAttempt(KEY).orElseThrow();
		assertThat(service.reserveAttempt(KEY)).isEmpty();
		assertThat(service.getRecentRemediationCount()).isEqualTo(1);

		service.releaseAttempt(attempt);
		assertThat(service.getRecentRemediationCount()).isZero();
	}

	/** Redis going away, or coming back empty, does not reset the cooldown. */
	@Test
	void theCooldownHoldsWhenRedisGoesDown() {
		assertThat(service.reserveAttempt(KEY)).isPresent();
		redis.goDown();

		assertThat(service.reserveAttempt(KEY)).isEmpty();
	}

	@Test
	void theCooldownOfAnAttemptWithoutRedisHoldsWhenRedisIsBack() {
		redis.goDown();
		assertThat(service.reserveAttempt(KEY)).isPresent();
		redis.comeBack();

		assertThat(service.reserveAttempt(KEY)).isEmpty();
		assertThat(otherReplica.reserveAttempt("website/another-pod")).isPresent();
		assertThat(service.getRecentRemediationCount()).isEqualTo(2);
	}

	/** Redis recorded the attempt, but its reply did not arrive in time. */
	@Test
	void anAttemptWhoseReplyIsLostCountsOnceAndCanBeReleased() {
		redis.loseReplies();
		Attempt attempt = service.reserveAttempt(KEY).orElseThrow();
		redis.comeBack();

		assertThat(service.getRecentRemediationCount()).isEqualTo(1);
		assertThat(otherReplica.getRecentRemediationCount()).isEqualTo(1);

		service.releaseAttempt(attempt);
		assertThat(otherReplica.reserveAttempt(KEY)).isPresent();
	}

	/** A release that does not reach Redis leaves the cooldown standing. */
	@Test
	void aLostReleaseHoldsTheCooldown() {
		Attempt attempt = service.reserveAttempt(KEY).orElseThrow();
		redis.goDown();
		service.releaseAttempt(attempt);
		redis.comeBack();

		assertThat(otherReplica.reserveAttempt(KEY)).isEmpty();
	}
}
