package dk.manyfold.website.api.v1;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.ref.Reference;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Tests for the heap rule of DeepHealthResource. */
@SuppressWarnings("PMD.DoNotCallGarbageCollectionExplicitly") // the tests are about collections
class DeepHealthHeapTest {

	private static final int ATTEMPTS = 20;
	private static final int CHUNK_BYTES = 64 * 1024;
	private static final int MAX_GARBAGE_CHUNKS = 1024;
	private static final int KEPT_CHUNKS = 256;

	/** Written so that the compiler cannot leave out the allocation. */
	private static final AtomicReference<byte[]> LAST_CHUNK = new AtomicReference<>();

	@ParameterizedTest
	@CsvSource({
			"0, 100, healthy",
			"74, 100, healthy",
			"75, 100, healthy",
			"76, 100, degraded",
			"90, 100, degraded",
			"91, 100, unhealthy",
			"100, 100, unhealthy",
			// The JVM reports -1 when the heap has no maximum.
			"91, -1, healthy",
			"91, 0, healthy"
	})
	void heapStatusFollowsTheShareLeftAfterACollection(long usedAfterGc, long max, String expected) {
		assertThat(DeepHealthResource.heapStatus(usedAfterGc, max)).isEqualTo(expected);
	}

	@Test
	void garbageSinceTheLastCollectionIsNotCounted() {
		// A collection can run at any time. Only an attempt without one says something.
		for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
			System.gc();
			long collections = collectionCount();
			long before = DeepHealthResource.heapAfterLastGc();
			boolean garbageShows = makeGarbageUntilTheHeapExceeds(before);
			long after = DeepHealthResource.heapAfterLastGc();

			if (garbageShows && collectionCount() == collections) {
				assertThat(after).isEqualTo(before);
				return;
			}
		}
		throw new AssertionError("no attempt of " + ATTEMPTS + " showed garbage without a collection");
	}

	@Test
	void dataThatStaysIsCounted() {
		System.gc();
		long before = DeepHealthResource.heapAfterLastGc();
		byte[][] kept = new byte[KEPT_CHUNKS][CHUNK_BYTES];
		System.gc();
		long after = DeepHealthResource.heapAfterLastGc();
		Reference.reachabilityFence(kept);

		// Half of it is enough: a collection may free other data at the same time.
		assertThat(after - before).isGreaterThan((long) KEPT_CHUNKS * CHUNK_BYTES / 2);
	}

	/**
	 * G1 counts its young generation in whole regions, so a little garbage does not
	 * show at once.
	 */
	private static boolean makeGarbageUntilTheHeapExceeds(long bytes) {
		for (int i = 0; i < MAX_GARBAGE_CHUNKS; i++) {
			LAST_CHUNK.set(new byte[CHUNK_BYTES]);
			if (ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed() > bytes) {
				return true;
			}
		}
		return false;
	}

	private static long collectionCount() {
		return ManagementFactory.getGarbageCollectorMXBeans().stream()
				.mapToLong(GarbageCollectorMXBean::getCollectionCount)
				.sum();
	}
}
