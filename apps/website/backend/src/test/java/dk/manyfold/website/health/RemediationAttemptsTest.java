package dk.manyfold.website.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;

import dk.manyfold.website.health.RemediationAttempts.Attempt;

import org.junit.jupiter.api.Test;

/** The cooldown and the hourly limit hold across both backend replicas. */
class RemediationAttemptsTest {

	private static final String RESOURCE = "website/deployment/website-backend";

	private static final Duration COOLDOWN = Duration.ofMinutes(5);

	private static final Instant START = Instant.parse("2026-12-23T09:00:00Z");

	private final StandInKeys redis = new StandInKeys();

	private final RemediationAttempts first = new RemediationAttempts(redis.dataSource());

	private final RemediationAttempts second = new RemediationAttempts(redis.dataSource());

	private static boolean reserve(RemediationAttempts replica, String resource, Duration afterStart) {
		return replica.reserve(Attempt.on(resource, START.plus(afterStart)), COOLDOWN, 3);
	}

	@Test
	void anAttemptByOneReplicaHoldsTheOthersCooldown() {
		assertThat(reserve(first, RESOURCE, Duration.ZERO)).isTrue();

		assertThat(reserve(second, RESOURCE, Duration.ofMinutes(4))).isFalse();
		assertThat(reserve(second, RESOURCE, COOLDOWN)).isFalse();
		assertThat(reserve(second, RESOURCE, COOLDOWN.plusMillis(1))).isTrue();
	}

	@Test
	void theHourlyLimitCountsBothReplicas() {
		assertThat(reserve(first, RESOURCE, Duration.ZERO)).isTrue();
		assertThat(reserve(second, RESOURCE, Duration.ofMinutes(10))).isTrue();
		assertThat(reserve(first, RESOURCE, Duration.ofMinutes(20))).isTrue();

		assertThat(reserve(second, RESOURCE, Duration.ofMinutes(59))).isFalse();
		assertThat(reserve(second, RESOURCE, Duration.ofMinutes(60))).isTrue();
	}

	/** One resource's name can be the end of another's. */
	@Test
	void resourcesDoNotShareACooldown() {
		assertThat(reserve(first, "website/pod-a", Duration.ZERO)).isTrue();

		assertThat(reserve(first, "website/pod-b", Duration.ZERO)).isTrue();
		assertThat(reserve(first, "site/pod-a", Duration.ZERO)).isTrue();
	}

	@Test
	void aReleasedAttemptDoesNotCount() {
		Attempt attempt = Attempt.on(RESOURCE, START);
		assertThat(first.reserve(attempt, COOLDOWN, 3)).isTrue();
		first.release(attempt);

		assertThat(second.recent(START)).isEmpty();
		assertThat(reserve(second, RESOURCE, Duration.ofSeconds(1))).isTrue();
	}

	@Test
	void bothReplicasSeeTheAttemptsOfTheLastHour() {
		reserve(first, "website/pod-a", Duration.ZERO);
		reserve(second, "website/pod-b", Duration.ofMinutes(30));

		assertThat(first.recent(START.plus(Duration.ofMinutes(59)))).hasSize(2);
		assertThat(second.recent(START.plus(Duration.ofMinutes(59)))).hasSize(2);
		assertThat(first.recent(START.plus(Duration.ofMinutes(60)))).singleElement().asString()
				.endsWith(" website/pod-b");
	}
}
