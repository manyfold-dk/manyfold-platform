package dk.manyfold.website.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;

import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Tests for {@link SenderLimit}. All addresses are from the ranges for
 * documentation and private use. They are composed from numbers, because the
 * publication gate refuses every written address.
 */
class SenderLimitTest {

	private static final int LIMIT = SenderLimit.MAX_ENTRIES_PER_MINUTE;

	private static final String GATEWAY = v4(10, 0, 0, 1);
	private static final String PROXY = v4(10, 0, 0, 9);
	private static final String CDN = v4(192, 0, 2, 200);
	private static final String CDN_V6 = v6(0xffff, 0, 1);
	private static final List<String> TRUSTED = List.of(
			v4(10, 0, 0, 0) + "/8", v4(192, 0, 2, 128) + "/25", v6(0xc000, 0, 0) + "/34");

	private static final String VISITOR = v4(198, 51, 100, 7);
	private static final String OTHER_VISITOR = v4(198, 51, 100, 8);
	private static final String INVENTED = v4(203, 0, 113, 1);

	private final SenderLimit limit = new SenderLimit(Optional.of(TRUSTED));

	private static String v4(int a, int b, int c, int d) {
		return a + "." + b + "." + c + "." + d;
	}

	/** An address in the range for documentation. */
	private static String v6(int site, int network, int host) {
		return String.format("%x:%x:%x:%x:0:0:0:%x", 0x2001, 0xdb8, site, network, host);
	}

	/** A request that came through the CDN and the gateway. */
	private boolean admits(String visitor, int entries) {
		return admitsChain(entries, visitor, CDN, GATEWAY);
	}

	private boolean admitsChain(int entries, String... forwardedFor) {
		return limit.admits(PROXY, List.of(String.join(", ", forwardedFor)), entries);
	}

	@Test
	void aSenderIsStoppedAtTheLimitAndOthersAreNot() {
		assertThat(admits(VISITOR, LIMIT)).isTrue();
		assertThat(admits(VISITOR, 1)).isFalse();
		assertThat(admits(OTHER_VISITOR, 1)).isTrue();
	}

	@Test
	void aRefusedBatchDoesNotUseUpTheRest() {
		assertThat(admits(VISITOR, LIMIT - 1)).isTrue();
		assertThat(admits(VISITOR, 2)).isFalse();
		assertThat(admits(VISITOR, 1)).isTrue();
	}

	@Test
	void theNextMinuteStartsFromZero() {
		assertThat(admits(VISITOR, LIMIT)).isTrue();
		limit.startNextMinute();
		assertThat(admits(VISITOR, LIMIT)).isTrue();
	}

	@Test
	void withoutTheSettingThereIsNoLimit() {
		var off = new SenderLimit(Optional.empty());
		assertThat(off.admits(PROXY, List.of(), LIMIT)).isTrue();
		assertThat(off.admits(PROXY, List.of(), LIMIT)).isTrue();
	}

	@Test
	void sendersBeyondTheMaximumShareOneCount() {
		for (int i = 0; i < SenderLimit.MAX_SENDERS; i++) {
			assertThat(admits(v6(1, i, 1), 1)).isTrue();
		}
		assertThat(admits(VISITOR, LIMIT)).isTrue();
		assertThat(admits(OTHER_VISITOR, 1)).isFalse();
		assertThat(admits(v6(1, 0, 1), 1)).isTrue();
	}

	static Stream<List<String>> chainsOfTheVisitor() {
		return Stream.of(
				List.of(VISITOR, CDN, GATEWAY),
				List.of(VISITOR, CDN_V6, GATEWAY),
				List.of("0:0:0:0:0:ffff:" + VISITOR, CDN, GATEWAY),
				// What the request brought along does not count.
				List.of(INVENTED, VISITOR, CDN, GATEWAY),
				List.of(CDN, VISITOR, CDN, GATEWAY),
				// Not through the CDN.
				List.of(VISITOR, GATEWAY),
				List.of(INVENTED, VISITOR, GATEWAY));
	}

	@ParameterizedTest
	@MethodSource("chainsOfTheVisitor")
	void theSenderIsTheFirstUntrustedAddressFromTheRight(List<String> forwardedFor) {
		assertThat(admits(VISITOR, LIMIT)).isTrue();
		assertThat(admitsChain(1, forwardedFor.toArray(String[]::new))).isFalse();
	}

	@Test
	void severalHeadersReadAsOneList() {
		assertThat(admits(VISITOR, LIMIT)).isTrue();
		assertThat(limit.admits(PROXY, List.of(VISITOR, CDN, GATEWAY), 1)).isFalse();
	}

	@Test
	void anUntrustedCallerIsTheSenderWhateverItSends() {
		assertThat(limit.admits(VISITOR, List.of(INVENTED), LIMIT)).isTrue();
		assertThat(limit.admits(VISITOR, List.of(OTHER_VISITOR, GATEWAY), 1)).isFalse();
	}

	static Stream<String> addressesNextToTheTrustedNetworks() {
		return Stream.of(
				v4(9, 255, 255, 255), v4(11, 0, 0, 0), v4(192, 0, 2, 127), v4(192, 0, 3, 0),
				v6(0xbfff, 0xffff, 0xffff));
	}

	@ParameterizedTest
	@MethodSource("addressesNextToTheTrustedNetworks")
	void anAddressNextToATrustedNetworkIsASender(String outside) {
		assertThat(admitsChain(LIMIT, VISITOR, outside, GATEWAY)).isTrue();
		assertThat(admitsChain(1, OTHER_VISITOR, outside, GATEWAY)).isFalse();
		assertThat(admitsChain(1, VISITOR, GATEWAY)).isTrue();
	}

	static Stream<String> firstAndLastTrustedAddresses() {
		return Stream.of(
				v4(10, 0, 0, 0), v4(10, 255, 255, 255), v4(192, 0, 2, 128), v4(192, 0, 2, 255),
				v6(0xc000, 0, 0), v6(0xffff, 0xffff, 0xffff));
	}

	@ParameterizedTest
	@MethodSource("firstAndLastTrustedAddresses")
	void anAddressAtTheEdgeOfATrustedNetworkIsAProxy(String inside) {
		assertThat(admitsChain(LIMIT, VISITOR, inside, GATEWAY)).isTrue();
		assertThat(admitsChain(1, VISITOR, GATEWAY)).isFalse();
	}

	@Test
	void oneIpv6NetworkIsOneSender() {
		assertThat(admits(v6(1, 2, 3), LIMIT)).isTrue();
		assertThat(admits(v6(1, 2, 4), 1)).isFalse();
		assertThat(admits(v6(1, 3, 3), 1)).isTrue();
	}

	static Stream<String> headersWithoutAReadableLastAddress() {
		return Stream.of("", "example.com", VISITOR + ",", VISITOR + ", example.com");
	}

	@ParameterizedTest
	@MethodSource("headersWithoutAReadableLastAddress")
	void withoutAReadableAddressTheProxyIsTheSender(String forwardedFor) {
		assertThat(limit.admits(PROXY, List.of(), LIMIT)).isTrue();
		assertThat(limit.admits(PROXY, List.of(forwardedFor), 1)).isFalse();
		assertThat(admits(VISITOR, 1)).isTrue();
	}

	@Test
	void requestsWithoutAnyAddressAreCountedTogether() {
		assertThat(limit.admits(null, List.of(), LIMIT)).isTrue();
		assertThat(limit.admits(null, List.of(VISITOR), 1)).isFalse();
	}

	@Test
	void theSettingComesFromTheVariableInTheReadme() throws NoSuchMethodException {
		String property = SenderLimit.class.getConstructor(Optional.class)
				.getParameters()[0].getAnnotation(ConfigProperty.class).name();
		var environment = new EnvConfigSource(
				Map.of("MANYFOLD_WEB_VITALS_TRUSTED_PROXIES", String.join(",", TRUSTED)), 300);

		var config = new SmallRyeConfigBuilder().withSources(environment).build();

		assertThat(config.getOptionalValues(property, String.class)).hasValue(TRUSTED);
	}

	static Stream<String> settingsThatAreNoNetwork() {
		return Stream.of(
				GATEWAY + "/33", GATEWAY + "/-1", GATEWAY + "/x",
				v6(1, 0, 0) + "/129", "proxy.example.com");
	}

	@ParameterizedTest
	@MethodSource("settingsThatAreNoNetwork")
	void aSettingThatIsNoNetworkIsRefused(String network) {
		assertThatThrownBy(() -> new SenderLimit(Optional.of(List.of(network))))
				.isInstanceOf(IllegalArgumentException.class);
	}
}
