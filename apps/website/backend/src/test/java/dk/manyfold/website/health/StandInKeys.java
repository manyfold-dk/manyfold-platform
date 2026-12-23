package dk.manyfold.website.health;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.quarkus.redis.datasource.ReactiveRedisDataSource;
import io.quarkus.redis.datasource.RedisDataSource;
import io.quarkus.redis.datasource.value.SetArgs;
import io.quarkus.redis.datasource.value.ValueCommands;

import io.smallrye.mutiny.Uni;

import io.vertx.mutiny.redis.client.Response;
import io.vertx.redis.client.ResponseType;

/**
 * String keys as Redis keeps them, on a clock the test moves: {@code GET},
 * {@code SET} with {@code NX}, {@code XX} and {@code EX}, the lease's renewal
 * script, and the attempts' sorted set with its script, {@code ZREM} and
 * {@code ZRANGEBYSCORE}. Every replica in a test gets its {@link #dataSource()}
 * from the same instance, as every backend replica talks to the same Redis. The
 * commands themselves were checked against Redis 7.4 (see the pull requests of
 * issues #529 and #531).
 */
final class StandInKeys {

	private record Entry(String value, Instant expiresAt) {
	}

	private final Map<String, Entry> keys = new HashMap<>();

	/** The members of {@link RemediationAttempts#KEY} and their scores. */
	private final Map<String, Long> attempts = new HashMap<>();

	private Instant now = Instant.parse("2026-09-27T10:00:00Z");

	/** Redis cannot be reached. */
	private volatile boolean down;

	/** Redis does what it is asked, and the reply does not arrive. */
	private volatile boolean repliesLost;

	/** Let time pass: keys whose expiry falls in it are gone. */
	synchronized void advance(Duration duration) {
		now = now.plus(duration);
	}

	void goDown() {
		down = true;
	}

	void loseReplies() {
		repliesLost = true;
	}

	void comeBack() {
		down = false;
		repliesLost = false;
	}

	/** The key's value, or null when it is absent or expired. */
	synchronized String get(String key) {
		Entry entry = keys.get(key);
		if (entry == null || (entry.expiresAt() != null && !now.isBefore(entry.expiresAt()))) {
			keys.remove(key);
			return null;
		}
		return entry.value();
	}

	/** Write the key directly, as another client would. */
	synchronized void put(String key, String value, Duration ttl) {
		keys.put(key, new Entry(value, now.plus(ttl)));
	}

	/** @return true when the key was set */
	private synchronized boolean set(String key, String value, List<String> args) {
		boolean exists = get(key) != null;
		if (args.contains("NX") && exists || args.contains("XX") && !exists) {
			return false;
		}
		int ex = args.indexOf("EX");
		Instant expiresAt = ex >= 0 ? now.plusSeconds(Long.parseLong(args.get(ex + 1))) : null;
		keys.put(key, new Entry(value, expiresAt));
		return true;
	}

	/**
	 * {@link RemediationWorkerLease#RENEW_SCRIPT}: GET, compare, EXPIRE, in one
	 * step.
	 */
	private synchronized long renew(String key, String value, long seconds) {
		if (!value.equals(get(key))) {
			return 0;
		}
		keys.put(key, new Entry(value, now.plusSeconds(seconds)));
		return 1;
	}

	/** {@link RemediationAttempts#RESERVE_SCRIPT}, in one step. */
	private synchronized long reserve(String member, long time, long windowStart, long cooldownStart,
			int limit) {
		attempts.values().removeIf(score -> score <= windowStart);
		List<Long> onResource = attempts.entrySet().stream()
				.filter(attempt -> attempt.getKey().substring(37).equals(member.substring(37)))
				.map(Map.Entry::getValue).toList();
		if (onResource.size() >= limit || onResource.stream().anyMatch(score -> score >= cooldownStart)) {
			return 0;
		}
		attempts.put(member, time);
		return 1;
	}

	private synchronized long remove(String member) {
		return attempts.remove(member) != null ? 1 : 0;
	}

	private synchronized List<String> membersAfter(long time) {
		return attempts.entrySet().stream().filter(attempt -> attempt.getValue() > time)
				.map(Map.Entry::getKey).toList();
	}

	RedisDataSource dataSource() {
		InvocationHandler values = (proxy, method, args) -> {
			checkUp();
			switch (method.getName()) {
				case "get" :
					return get((String) args[0]);
				case "set" :
					set((String) args[0], (String) args[1], argsOf(args[2]));
					return null;
				case "setAndChanged" :
					return set((String) args[0], (String) args[1], argsOf(args[2]));
				default :
					throw new UnsupportedOperationException(method.getName());
			}
		};
		InvocationHandler reactive = (proxy, method, args) -> {
			if (!"execute".equals(method.getName())) {
				throw new UnsupportedOperationException(method.getName());
			}
			return Uni.createFrom().emitter(reply -> {
				checkUp();
				Response response = execute((String) args[0], (String[]) args[1]);
				if (!repliesLost) {
					reply.complete(response);
				}
			});
		};
		InvocationHandler dataSource = (proxy, method, args) -> {
			switch (method.getName()) {
				case "value" :
					return proxy(ValueCommands.class, values);
				case "execute" :
					checkUp();
					return execute((String) args[0], (String[]) args[1]);
				case "getReactive" :
					return proxy(ReactiveRedisDataSource.class, reactive);
				default :
					throw new UnsupportedOperationException(method.getName());
			}
		};
		return proxy(RedisDataSource.class, dataSource);
	}

	private void checkUp() {
		if (down) {
			throw new IllegalStateException("Redis is unreachable");
		}
	}

	private Response execute(String command, String... args) {
		if ("EVAL".equals(command) && "1".equals(args[1])) {
			if (RemediationWorkerLease.RENEW_SCRIPT.equals(args[0]) && args.length == 5) {
				return integer(renew(args[2], args[3], Long.parseLong(args[4])));
			}
			if (RemediationAttempts.RESERVE_SCRIPT.equals(args[0]) && args.length == 10
					&& RemediationAttempts.KEY.equals(args[2])) {
				String member = args[7] + " " + args[8];
				return integer(reserve(member, Long.parseLong(args[3]), Long.parseLong(args[4]),
						Long.parseLong(args[5]), Integer.parseInt(args[6])));
			}
		}
		if ("ZREM".equals(command) && args.length == 2 && RemediationAttempts.KEY.equals(args[0])) {
			return integer(remove(args[1]));
		}
		if ("ZRANGEBYSCORE".equals(command) && args.length == 3 && RemediationAttempts.KEY.equals(args[0])
				&& args[1].startsWith("(") && "+inf".equals(args[2])) {
			return strings(membersAfter(Long.parseLong(args[1].substring(1))));
		}
		throw new UnsupportedOperationException(command);
	}

	private static List<String> argsOf(Object setArgs) {
		return ((SetArgs) setArgs).toArgs().stream().map(String::valueOf).toList();
	}

	/** An integer reply, as the Redis client hands it over. */
	private static Response integer(long value) {
		InvocationHandler reply = (proxy, method, args) -> switch (method.getName()) {
			case "type" -> ResponseType.NUMBER;
			case "toInteger" -> (int) value;
			case "toLong" -> value;
			case "toNumber" -> value;
			case "toString" -> String.valueOf(value);
			default -> throw new UnsupportedOperationException(method.getName());
		};
		return Response.newInstance(proxy(io.vertx.redis.client.Response.class, reply));
	}

	/** A reply of several strings, as the Redis client hands it over. */
	private static Response strings(List<String> values) {
		InvocationHandler reply = (proxy, method, args) -> switch (method.getName()) {
			case "type" -> ResponseType.MULTI;
			case "size" -> values.size();
			case "get" -> string(values.get((int) args[0]));
			default -> throw new UnsupportedOperationException(method.getName());
		};
		return Response.newInstance(proxy(io.vertx.redis.client.Response.class, reply));
	}

	private static io.vertx.redis.client.Response string(String value) {
		InvocationHandler reply = (proxy, method, args) -> switch (method.getName()) {
			case "type" -> ResponseType.BULK;
			case "toString" -> value;
			default -> throw new UnsupportedOperationException(method.getName());
		};
		return proxy(io.vertx.redis.client.Response.class, reply);
	}

	private static <T> T proxy(Class<T> type, InvocationHandler handler) {
		ClassLoader loader = Thread.currentThread().getContextClassLoader();
		return type.cast(Proxy.newProxyInstance(loader, new Class<?>[]{type}, handler));
	}
}
