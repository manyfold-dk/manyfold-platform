package dk.manyfold.website.health;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import io.quarkus.redis.datasource.RedisDataSource;

import io.vertx.mutiny.redis.client.Response;

/**
 * The restart attempts of the last hour, in the Redis both backend replicas
 * share (issue #531).
 *
 * <p>
 * Only one replica runs auto-remediation ({@link RemediationWorkerLease}), and
 * either replica can get an operator's restart or the health page's request for
 * the summary. Kept here, the cooldown and the hourly limit hold across both
 * replicas and across a hand-over of the lease, and both report the same
 * number.
 *
 * <p>
 * One sorted set holds every attempt: its member is a random id and the
 * resource, its score the attempt's time. A new attempt drops what is older
 * than an hour, and the key expires an hour after the last one. Redis keeps it
 * in memory only, so a new Redis pod starts empty.
 *
 * <p>
 * Every method throws when Redis gives no answer within {@link #TIMEOUT}; the
 * caller decides what that means. Redis may still have done what was asked.
 */
@ApplicationScoped
public class RemediationAttempts {

	static final String KEY = "platform:remediation:attempts";

	/** How long an attempt counts toward the limit and the summary. */
	static final Duration WINDOW = Duration.ofHours(1);

	/**
	 * How long a call waits for Redis, in place of the client's 10 seconds: the
	 * health page shows nothing until its summary arrives, and it is needed most
	 * when something is down.
	 */
	static final Duration TIMEOUT = Duration.ofSeconds(2);

	/**
	 * Drop what has left the window, then record the attempt if the resource's
	 * hourly limit and cooldown allow it. It runs as one step on the server, so two
	 * replicas cannot both pass the check. A member is a 36-character id, a space
	 * and the resource. Arguments: the attempt's time, the start of the window, the
	 * start of the cooldown (all in milliseconds), the limit, the attempt's id, the
	 * resource, the key's lifetime in seconds.
	 */
	static final String RESERVE_SCRIPT = """
			redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', ARGV[2])
			local count, last = 0, nil
			for _, member in ipairs(redis.call('ZRANGE', KEYS[1], 0, -1)) do
			  if string.sub(member, 38) == ARGV[6] then
			    count = count + 1
			    last = member
			  end
			end
			if count >= tonumber(ARGV[4]) then return 0 end
			if last and tonumber(redis.call('ZSCORE', KEYS[1], last)) >= tonumber(ARGV[3]) then return 0 end
			redis.call('ZADD', KEYS[1], ARGV[1], ARGV[5] .. ' ' .. ARGV[6])
			redis.call('EXPIRE', KEYS[1], ARGV[7])
			return 1
			""";

	/**
	 * One restart attempt.
	 *
	 * @param id
	 *            a random UUID, 36 characters
	 * @param resource
	 *            what was restarted
	 * @param time
	 *            when it was reserved
	 */
	record Attempt(String id, String resource, Instant time) {

		static Attempt on(String resource, Instant time) {
			return new Attempt(UUID.randomUUID().toString(), resource, time);
		}

		/** The attempt's member in the sorted set. */
		String member() {
			return id + " " + resource;
		}
	}

	private final RedisDataSource redis;

	@Inject
	public RemediationAttempts(RedisDataSource redis) {
		this.redis = redis;
	}

	/**
	 * Record the attempt if its resource's cooldown and hourly limit allow it.
	 *
	 * @return false when blocked
	 */
	boolean reserve(Attempt attempt, Duration cooldown, int maxAttempts) {
		Instant now = attempt.time();
		return execute("EVAL", RESERVE_SCRIPT, "1", KEY,
				millis(now), millis(now.minus(WINDOW)), millis(now.minus(cooldown)),
				String.valueOf(maxAttempts), attempt.id(), attempt.resource(),
				String.valueOf(WINDOW.toSeconds())).toInteger() == 1;
	}

	/** Remove an attempt whose action did not happen. */
	void release(Attempt attempt) {
		execute("ZREM", KEY, attempt.member());
	}

	/** The members of the last hour, on every resource, by either replica. */
	Set<String> recent(Instant now) {
		Response members = execute("ZRANGEBYSCORE", KEY, "(" + millis(now.minus(WINDOW)), "+inf");
		Set<String> recent = new HashSet<>();
		for (int i = 0; i < members.size(); i++) {
			recent.add(members.get(i).toString());
		}
		return recent;
	}

	private Response execute(String command, String... args) {
		return redis.getReactive().execute(command, args).await().atMost(TIMEOUT);
	}

	private static String millis(Instant instant) {
		return String.valueOf(instant.toEpochMilli());
	}
}
