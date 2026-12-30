package dk.manyfold.website.metrics;

import java.math.BigInteger;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import jakarta.enterprise.context.ApplicationScoped;

import io.quarkus.runtime.Startup;
import io.quarkus.scheduler.Scheduled;

import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Limits how many Web Vitals entries one sender adds in a minute, so that the
 * figures stay a picture of all visitors.
 *
 * <p>
 * Behind proxies the connection's address is the last proxy's. Each proxy
 * appends the address it was called from to {@code X-Forwarded-For}. The sender
 * is the first address from the right that is not a trusted proxy: what stands
 * to the left of it came with the request and does not count. Without the
 * setting there is no limit, because all visitors would be one sender. The
 * connection's address must be the real one, so
 * {@code quarkus.http.proxy.proxy-address-forwarding} stays off.
 *
 * <p>
 * The addresses stay in memory for at most a minute and are not logged. Each
 * replica counts for itself.
 */
@Startup // a wrong setting stops the start, not the first request
@ApplicationScoped
public class SenderLimit {

	/**
	 * A page view sends about five entries, and an office can share one address.
	 */
	static final int MAX_ENTRIES_PER_MINUTE = 300;

	/**
	 * Senders counted one by one; any further ones in that minute share one count.
	 */
	static final int MAX_SENDERS = 10_000;

	private static final String FURTHER_SENDERS = "further";

	/**
	 * An IPv6 subscriber gets at least a /64 network and can use every address in
	 * it.
	 */
	private static final int IPV6_NETWORK_BYTES = 8;

	private final Optional<List<Network>> trustedProxies;

	private final Map<String, Integer> entriesBySender = new HashMap<>();

	public SenderLimit(
			@ConfigProperty(name = "manyfold.web-vitals.trusted-proxies") Optional<List<String>> networks) {
		this.trustedProxies = networks.map(list -> list.stream().map(Network::parse).toList());
	}

	/**
	 * Counts the entries for their sender. False when the sender would exceed the
	 * limit; then nothing is counted.
	 */
	public boolean admits(String connectionAddress, List<String> forwardedFor, int entries) {
		return trustedProxies.isEmpty()
				|| admits(senderOf(connectionAddress, forwardedFor, trustedProxies.get()), entries);
	}

	@Scheduled(every = "60s")
	synchronized void startNextMinute() {
		entriesBySender.clear();
	}

	private synchronized boolean admits(String sender, int entries) {
		boolean counted = entriesBySender.containsKey(sender) || entriesBySender.size() < MAX_SENDERS;
		String key = counted ? sender : FURTHER_SENDERS;
		int total = entriesBySender.getOrDefault(key, 0) + entries;
		if (total > MAX_ENTRIES_PER_MINUTE) {
			return false;
		}
		entriesBySender.put(key, total);
		return true;
	}

	private static String senderOf(String connectionAddress, List<String> forwardedFor, List<Network> trusted) {
		List<String> hops = new ArrayList<>(List.of(String.join(",", forwardedFor).split(",", -1)));
		hops.add(connectionAddress == null ? "" : connectionAddress);
		String sender = FURTHER_SENDERS;
		for (String hop : hops.reversed()) {
			Optional<InetAddress> address = parse(hop);
			if (address.isEmpty()) {
				return sender;
			}
			sender = networkOf(address.get());
			if (trusted.stream().noneMatch(network -> network.contains(address.get()))) {
				return sender;
			}
		}
		return sender;
	}

	private static Optional<InetAddress> parse(String address) {
		try {
			return Optional.of(InetAddress.ofLiteral(address.trim()));
		} catch (IllegalArgumentException e) {
			return Optional.empty();
		}
	}

	private static String networkOf(InetAddress address) {
		byte[] bytes = address.getAddress();
		return HexFormat.of().formatHex(
				address instanceof Inet6Address ? Arrays.copyOf(bytes, IPV6_NETWORK_BYTES) : bytes);
	}

	/** A network in CIDR form; {@code bits} of its {@code size} bits are fixed. */
	private record Network(BigInteger prefix, int bits, int size) {

		static Network parse(String cidr) {
			String[] parts = cidr.trim().split("/", 2);
			byte[] address = InetAddress.ofLiteral(parts[0]).getAddress();
			int size = address.length * Byte.SIZE;
			int bits = parts.length == 1 ? size : Integer.parseInt(parts[1]);
			if (bits < 0 || bits > size) {
				throw new IllegalArgumentException("Not a network: " + cidr);
			}
			return new Network(new BigInteger(1, address).shiftRight(size - bits), bits, size);
		}

		boolean contains(InetAddress address) {
			byte[] bytes = address.getAddress();
			return bytes.length * Byte.SIZE == size
					&& new BigInteger(1, bytes).shiftRight(size - bits).equals(prefix);
		}
	}
}
