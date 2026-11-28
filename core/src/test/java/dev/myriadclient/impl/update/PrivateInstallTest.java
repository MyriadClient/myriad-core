package dev.myriadclient.impl.update;

import dev.myriadclient.impl.loader.Lease;
import dev.myriadclient.impl.loader.LeaseFixture;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.concurrent.CompletionException;

import static dev.myriadclient.impl.loader.LeaseFixture.NOW;
import static dev.myriadclient.impl.loader.LeaseFixture.TOKEN;
import static org.junit.jupiter.api.Assertions.*;

/**
 * An invite-only release as it arrives from Myriad's API (sealed, with a lease), before it's installed or updated to:
 * what the signed index says about the release decides, never what the API sent with it.
 */
class PrivateInstallTest {
	private static final byte[] JAR = "the release the Library lists".repeat(50).getBytes(StandardCharsets.UTF_8);
	private static final String SHA = HexFormat.of().formatHex(JarCheck.sha256(JAR));
	private final LeaseFixture lib = new LeaseFixture();
	private final Lease lease = lib.lease("my-addon", "1.2.0", JAR, NOW, TOKEN);
	private final byte[] sealed = lib.seal(JAR, lease);

	private String refused(String id, String version, long size, String sha, byte[] sealed, Lease lease, String token, long now) {
		return assertThrows(CompletionException.class, () -> PrivateInstall.open(id, version, size, sha, sealed, lease, token, now, lib.roots())).getCause().getMessage();
	}

	@Test
	void theListedReleaseOpensAndOnlyItsSealedFormIsKept() {
		PrivateInstall.Got got = PrivateInstall.open("my-addon", "1.2.0", JAR.length, SHA, sealed, lease, TOKEN, NOW, lib.roots());
		assertArrayEquals(JAR, got.jar());
		assertArrayEquals(sealed, got.kept().sealed());
		assertEquals(lease.text(), got.kept().lease());
		assertFalse(new String(got.kept().sealed(), StandardCharsets.ISO_8859_1).contains("the release the Library lists"));
	}

	/** A breached API sends a properly sealed and leased jar of its own choosing: it isn't the release the index signed. */
	@Test
	void aLeaseForAnotherJarThanTheIndexListsIsRefused() {
		byte[] other = "something the API made up".getBytes(StandardCharsets.UTF_8);
		Lease theirs = lib.lease("my-addon", "1.2.0", other, NOW, TOKEN);
		assertTrue(refused("my-addon", "1.2.0", JAR.length, SHA, lib.seal(other, theirs), theirs, TOKEN, NOW).contains("another release"));
		assertTrue(refused("my-addon", "1.2.0", JAR.length + 1, SHA, sealed, lease, TOKEN, NOW).contains("another release"), "another size");
		assertTrue(refused("my-addon", "1.2.1", JAR.length, SHA, sealed, lease, TOKEN, NOW).contains("another release"), "another version");
		assertTrue(refused("other-addon", "1.2.0", JAR.length, SHA, sealed, lease, TOKEN, NOW).contains("another release"), "another addon");
	}

	@Test
	void aLeaseThatIsntTheLibrarysOrIsOutOfDateIsRefused() {
		LeaseFixture stranger = new LeaseFixture();
		Lease forged = stranger.lease("my-addon", "1.2.0", JAR, NOW, TOKEN);
		assertTrue(refused("my-addon", "1.2.0", JAR.length, SHA, stranger.seal(JAR, forged), forged, TOKEN, NOW).contains("isn't one Myriad's Library made"));
		assertTrue(refused("my-addon", "1.2.0", JAR.length, SHA, sealed, lease, TOKEN, NOW + 30 * LeaseFixture.DAY).contains("out of date"));
	}

	@Test
	void aDownloadThatDoesntOpenIsRefused() {
		assertTrue(refused("my-addon", "1.2.0", JAR.length, SHA, sealed, lease, LeaseFixture.OTHER_TOKEN, NOW).contains("sign-in"));
		byte[] bad = sealed.clone();
		bad[bad.length - 1] ^= 1;
		assertTrue(refused("my-addon", "1.2.0", JAR.length, SHA, bad, lease, TOKEN, NOW).contains("doesn't open"));
		assertTrue(refused("my-addon", "1.2.0", JAR.length, SHA, JAR, lease, TOKEN, NOW).contains("doesn't open"), "a plain jar where the sealed one belongs");
	}
}
