package dev.myriadclient.impl.loader;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static dev.myriadclient.impl.loader.LeaseFixture.NOW;
import static dev.myriadclient.impl.loader.LeaseFixture.TOKEN;
import static org.junit.jupiter.api.Assertions.*;

class SealedTest {
	private static final byte[] JAR = "the addon's jar, as its developer signed it".repeat(40).getBytes(StandardCharsets.UTF_8);
	private final LeaseFixture lib = new LeaseFixture();
	private final Lease lease = lib.lease("my-addon", "1.2.0", JAR, NOW, TOKEN);
	private final byte[] sealed = lib.seal(JAR, lease);

	@Test
	void aSealedJarOpensWithItsLease() throws Exception {
		assertArrayEquals(JAR, Sealed.open(sealed, lease.contentKey(TOKEN), lease));
		assertFalse(new String(sealed, StandardCharsets.ISO_8859_1).contains("the addon's jar"), "what's kept on disk isn't the jar");
	}

	/** One changed bit anywhere in the file on disk, and nothing loads. */
	@Test
	void anyChangedByteIsRefused() {
		for (int at : new int[] {0, 4, 5, 16, 17, 200, sealed.length - 17, sealed.length - 1}) {
			byte[] bad = sealed.clone();
			bad[at] ^= 1;
			assertThrows(IOException.class, () -> Sealed.open(bad, lib.contentKey, lease), "byte " + at);
		}
		assertThrows(IOException.class, () -> Sealed.open(Arrays.copyOf(sealed, sealed.length - 1), lib.contentKey, lease), "cut short");
		assertThrows(IOException.class, () -> Sealed.open(Arrays.copyOf(sealed, sealed.length + 1), lib.contentKey, lease), "padded");
		assertThrows(IOException.class, () -> Sealed.open(new byte[0], lib.contentKey, lease));
		assertThrows(IOException.class, () -> Sealed.open(JAR, lib.contentKey, lease), "a plain jar put in its place");
	}

	/** A sealed jar is for one release and one player: passed off as another version, addon or player's, it doesn't open. */
	@Test
	void aSealedJarCantBePassedOffAsAnother() {
		assertThrows(IOException.class, () -> Sealed.open(sealed, lib.contentKey, lib.lease("my-addon", "1.3.0", JAR, NOW, TOKEN)), "another version");
		assertThrows(IOException.class, () -> Sealed.open(sealed, lib.contentKey, lib.lease("other-addon", "1.2.0", JAR, NOW, TOKEN)), "another addon");
		assertThrows(IOException.class, () -> Sealed.open(sealed, lib.contentKey, lib.lease("my-addon", "1.2.0", JAR, NOW, NOW + 100, TOKEN, LeaseFixture.OTHER_PLAYER)), "another player");
		assertThrows(IOException.class, () -> Sealed.open(sealed, LeaseFixture.random(32), lease), "another key");
		assertThrows(IOException.class, () -> Sealed.open(sealed, new byte[16], lease), "a short key");
	}

	/**
	 * A breach of the API swaps the stored jar and seals the swap correctly: it still isn't the jar the lease names
	 * (and the lease's hash is the signed version's, checked when the addon was installed).
	 */
	@Test
	void theJarInsideMustBeTheOneTheLeaseNames() {
		byte[] other = "something else entirely".getBytes(StandardCharsets.UTF_8);
		Lease forOther = lib.lease("my-addon", "1.2.0", other, NOW, TOKEN);
		Lease claimsJar = lib.resign(new Lease(forOther.id(), forOther.version(), JAR.length, lease.sha256(), forOther.uuid(), forOther.issued(), forOther.expires(), forOther.salt(),
			forOther.key(), forOther.signatures(), forOther.certKey(), forOther.certNotAfter(), forOther.certSignatures()));
		assertThrows(IOException.class, () -> Sealed.open(lib.seal(other, forOther), lib.contentKey, claimsJar));
		assertThrows(IOException.class, () -> Sealed.open(lib.seal(other, claimsJar), lib.contentKey, claimsJar), "sealed for the right release, the wrong jar inside");
	}
}
