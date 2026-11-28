package dev.myriadclient.impl.loader;

import dev.myriadclient.impl.loader.MemoryAddons.Refusal;
import dev.myriadclient.impl.loader.MemoryAddons.Renewer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.myriadclient.impl.loader.LeaseFixture.DAY;
import static dev.myriadclient.impl.loader.LeaseFixture.NOW;
import static dev.myriadclient.impl.loader.LeaseFixture.OTHER_TOKEN;
import static dev.myriadclient.impl.loader.LeaseFixture.TOKEN;
import static org.junit.jupiter.api.Assertions.*;

/**
 * What happens to an invite-only addon when the game starts: with and without a network, with a lease in date, out of
 * date or missing, with access taken away. In every case the jar opens only with a lease Myriad's Library signed, in
 * date, and the session it was issued to.
 */
class MemoryAddonsTest {
	private static final String ID = "my-addon", V = "1.2.0";
	private static final byte[] JAR = "the addon's jar".repeat(100).getBytes(StandardCharsets.UTF_8);
	private static final Renewer OFFLINE = (id, version, token) -> {
		throw new ConnectException("no network");
	};

	@TempDir
	Path game;
	private final LeaseFixture lib = new LeaseFixture();

	@BeforeEach
	void install() throws IOException {
		Lease lease = lib.lease(ID, V, JAR, NOW, TOKEN);
		PrivateStore.install(game, ID, V, lib.seal(JAR, lease), lease.text());
	}

	private byte[] open(long now, String token, Renewer renewer) throws Refusal {
		return MemoryAddons.unseal(game, ID, V, token, now, lib.roots(), renewer).jar();
	}

	private String refused(long now, String token, Renewer renewer) {
		return assertThrows(Refusal.class, () -> open(now, token, renewer)).getMessage();
	}

	/** The API as it answers a player who still has access: a new week, for whichever session asks. */
	private Renewer granted(long at, AtomicInteger asked) {
		return (id, version, token) -> {
			asked.incrementAndGet();
			return lib.lease(id, version, JAR, at, token);
		};
	}

	private static Renewer says(int status) {
		return (id, version, token) -> {
			throw new LeaseClient.Refused(status);
		};
	}

	/** No network, lease in date: it loads from the kept lease. */
	@Test
	void offlineWithALeaseInDateItLoads() throws Refusal {
		assertArrayEquals(JAR, open(NOW, TOKEN, OFFLINE));
		assertArrayEquals(JAR, open(NOW + 6 * DAY, TOKEN, OFFLINE));
		assertArrayEquals(JAR, open(NOW + 6 * DAY, TOKEN, null));
	}

	/** Online, lease in date: a new one is asked for all the same, and kept. */
	@Test
	void onlineEveryStartAsksForANewLease() throws Exception {
		AtomicInteger asked = new AtomicInteger();
		assertArrayEquals(JAR, open(NOW + 2 * DAY, TOKEN, granted(NOW + 2 * DAY, asked)));
		assertEquals(1, asked.get());
		assertEquals(NOW + 9 * DAY, Lease.parse(PrivateStore.lease(game, ID, V)).expires());
	}

	/** Access taken away, lease still in date: the next start that reaches the API doesn't load it, and drops the lease. */
	@Test
	void revokedAccessStopsItAtTheNextOnlineStart() {
		String why = refused(NOW + DAY, TOKEN, says(403));
		assertTrue(why.contains("access to it was taken away"), why);
		assertNull(PrivateStore.lease(game, ID, V));
		assertTrue(refused(NOW + DAY, TOKEN, OFFLINE).contains("access to it was taken away"), "nor offline after that");
	}

	/** Access given back: the next start online asks again despite the remembered refusal, and loads. One restart. */
	@Test
	void restoredAccessLoadsAtTheNextOnlineStart() throws Exception {
		assertTrue(refused(NOW + DAY, TOKEN, says(403)).contains("access to it was taken away"));
		assertTrue(refused(NOW + DAY, TOKEN, null).contains("access to it was taken away"), "offline, the reason stays");
		AtomicInteger asked = new AtomicInteger();
		assertArrayEquals(JAR, open(NOW + 2 * DAY, TOKEN, granted(NOW + 2 * DAY, asked)));
		assertEquals(1, asked.get());
		assertNull(PrivateStore.note(game, ID), "and the remembered refusal is gone");
	}

	/** A release withdrawn by the Library doesn't load, even with a lease in date. */
	@Test
	void aWithdrawnReleaseStopsAtTheNextOnlineStart() {
		assertTrue(refused(NOW + DAY, TOKEN, says(404)).contains("isn't available any more"));
	}

	/**
	 * No clear answer from the API (a sign-in that ended, a copy it has forgotten, a lease that doesn't check out, no
	 * answer at all): the kept lease in date still opens it, as offline.
	 */
	@Test
	void anUnclearAnswerFallsBackToTheKeptLease() throws Exception {
		LeaseFixture stranger = new LeaseFixture();
		for (Renewer r : new Renewer[] {says(401), says(409), (id, version, token) -> stranger.lease(id, version, JAR, NOW + DAY, token),
			(id, version, token) -> {
				throw new IOException("Myriad's API answered 503");
			}}) {
			assertArrayEquals(JAR, open(NOW + DAY, TOKEN, r));
		}
		assertTrue(Lease.parse(PrivateStore.lease(game, ID, V)).issued() == NOW, "and the kept lease is the old one");
	}

	/** The clock turned back, offline, to stretch a lease past its end: refused once it's behind the last start. */
	@Test
	void aClockTurnedBackBehindTheLastStartIsRefused() throws Refusal {
		assertArrayEquals(JAR, open(NOW + 6 * DAY, TOKEN, OFFLINE));
		String why = refused(NOW + 2 * DAY, TOKEN, OFFLINE);
		assertTrue(why.contains("clock is behind") && why.contains("go online"), why);
		assertArrayEquals(JAR, open(NOW + 6 * DAY - 1800, TOKEN, OFFLINE), "within the hour is a clock's ordinary correction");
		// Again and again at the same day is still behind: the mark only moves on.
		assertTrue(refused(NOW + 2 * DAY, TOKEN, OFFLINE).contains("clock is behind"));
	}

	/**
	 * The clock held at the same moment before every start, offline, after access ended: play time moves the mark on
	 * (the game marks it every minute), so it stops after an hour's play at most, however many starts.
	 */
	@Test
	void aClockHeldStillBeforeEveryStartStopsAfterAnHoursPlay() throws Exception {
		long held = NOW + 6 * DAY;
		assertArrayEquals(JAR, open(held, TOKEN, OFFLINE));
		PrivateStore.saw(game, ID, held + 40 * 60); // forty minutes' play
		assertArrayEquals(JAR, open(held, TOKEN, OFFLINE), "still within the hour");
		PrivateStore.saw(game, ID, held + 70 * 60); // and another half hour
		assertTrue(refused(held, TOKEN, OFFLINE).contains("clock is behind"));
	}

	/** A clock that was ahead and is right again: one start online sets the mark from the API's time. */
	@Test
	void goingOnlineOnceClearsAClockThatWasAhead() throws Refusal {
		assertArrayEquals(JAR, open(NOW + 6 * DAY, TOKEN, OFFLINE));
		assertTrue(refused(NOW + DAY, TOKEN, OFFLINE).contains("clock is behind"));
		AtomicInteger asked = new AtomicInteger();
		assertArrayEquals(JAR, open(NOW + DAY, TOKEN, granted(NOW + DAY, asked)));
		assertArrayEquals(JAR, open(NOW + DAY, TOKEN, OFFLINE), "and offline again after");
	}

	/** Revoked, offline, clock turned back: the lease still ends, a week at most after the last renewal. */
	@Test
	void aRevokedPlayerOfflineCantKeepItByTurningTheClockBack() throws Refusal {
		for (long day = 1; day <= 6; day++) assertArrayEquals(JAR, open(NOW + day * DAY, TOKEN, OFFLINE));
		assertTrue(refused(NOW + 8 * DAY, TOKEN, OFFLINE).contains("lease ran out"));
		assertTrue(refused(NOW + 3 * DAY, TOKEN, OFFLINE).contains("clock is behind"), "turned back into the week");
	}

	/** No network, lease run out: it doesn't load, and says what to do. */
	@Test
	void offlineWithALeaseRunOutItDoesntLoad() {
		String why = refused(NOW + 8 * DAY, TOKEN, OFFLINE);
		assertTrue(why.contains("lease ran out") && why.contains("go online"), why);
		assertTrue(refused(NOW + 8 * DAY, TOKEN, null).contains("lease ran out"));
		assertNotNull(PrivateStore.lease(game, ID, V), "the old lease stays; nothing was dropped for being offline");
	}

	/** Online, lease run out: it's renewed, loads, and the new lease is kept for next time. */
	@Test
	void onlineARunOutLeaseIsRenewedAndKept() throws Exception {
		AtomicInteger asked = new AtomicInteger();
		assertArrayEquals(JAR, open(NOW + 8 * DAY, TOKEN, granted(NOW + 8 * DAY, asked)));
		assertEquals(1, asked.get());
		assertEquals(NOW + 15 * DAY, Lease.parse(PrivateStore.lease(game, ID, V)).expires());
		assertArrayEquals(JAR, open(NOW + 14 * DAY, TOKEN, OFFLINE), "and the next start needs no network again");
	}

	/** Access taken away: the renewal is refused, the lease is dropped, and it stays off offline too, saying why. */
	@Test
	void aRevokedPlayersAddonStopsLoadingWhenTheLeaseEnds() throws Refusal {
		assertArrayEquals(JAR, open(NOW + 6 * DAY, TOKEN, OFFLINE), "until the lease ends, an offline player keeps it: that's the week");
		String why = refused(NOW + 8 * DAY, TOKEN, says(403));
		assertTrue(why.contains("access to it was taken away"), why);
		assertNull(PrivateStore.lease(game, ID, V));
		assertTrue(refused(NOW + 8 * DAY, TOKEN, OFFLINE).contains("access to it was taken away"), "the reason is kept");
		assertTrue(refused(NOW, TOKEN, OFFLINE).contains("access to it was taken away"), "and turning the clock back finds no lease to revive");
	}

	/** Signed out, or the session gone from disk: nothing opens, whatever the lease says. */
	@Test
	void withoutTheSessionNothingOpens() {
		assertTrue(refused(NOW, null, OFFLINE).contains("sign in"));
		assertTrue(refused(NOW, null, (id, version, token) -> fail("nothing to ask with")).contains("sign in"));
		assertTrue(refused(NOW + 8 * DAY, TOKEN, says(401)).contains("sign-in has ended"));
	}

	/** The files copied to another player's game (or kept after signing in afresh): the lease is someone else's. */
	@Test
	void anotherSessionNeedsItsOwnLease() throws Exception {
		String why = refused(NOW, OTHER_TOKEN, OFFLINE);
		assertTrue(why.contains("earlier sign-in") && why.contains("go online"), why);
		assertTrue(refused(NOW, OTHER_TOKEN, says(403)).contains("access to it was taken away"), "and the API gives a stranger none");
		// The same player, signed in again, with access: one renewal and it loads.
		install();
		AtomicInteger asked = new AtomicInteger();
		assertArrayEquals(JAR, open(NOW, OTHER_TOKEN, granted(NOW, asked)));
		assertEquals(1, asked.get());
	}

	/** The clock set back to before the lease: refused outright, and the API isn't asked to paper over it. */
	@Test
	void aClockSetBackIsRefused() {
		assertTrue(refused(NOW - 30 * DAY, TOKEN, (id, version, token) -> fail("not a renewal's business")).contains("clock"));
	}

	/** A lease file edited by hand (a later expiry) is no lease: offline that's the end of it. */
	@Test
	void anEditedLeaseFileOpensNothing() throws Exception {
		String text = PrivateStore.lease(game, ID, V);
		long expires = Lease.parse(text).expires();
		PrivateStore.putLease(game, ID, V, text.replace("expires=" + expires, "expires=" + (expires + 300 * DAY)));
		String why = refused(NOW + 8 * DAY, TOKEN, OFFLINE);
		assertTrue(why.contains("isn't one Myriad's Library made"), why);
		PrivateStore.putLease(game, ID, V, "garbage");
		assertTrue(refused(NOW, TOKEN, OFFLINE).contains("lease is missing"));
	}

	/** A lease for another version or addon dropped in its place isn't used. */
	@Test
	void aLeaseForSomethingElseIsntUsed() throws Exception {
		PrivateStore.putLease(game, ID, V, lib.lease(ID, "1.3.0", JAR, NOW, TOKEN).text());
		assertTrue(refused(NOW, TOKEN, OFFLINE).contains("lease is missing"));
		PrivateStore.putLease(game, ID, V, lib.lease("other-addon", V, JAR, NOW, TOKEN).text());
		assertTrue(refused(NOW, TOKEN, OFFLINE).contains("lease is missing"));
	}

	/** Whoever answers for the API (a hostile network, a breach): only a lease the root keys vouch for is taken. */
	@Test
	void aRenewalThatDoesntCheckOutIsRefused() {
		LeaseFixture stranger = new LeaseFixture();
		assertTrue(refused(NOW + 8 * DAY, TOKEN, (id, version, token) -> stranger.lease(id, version, JAR, NOW + 8 * DAY, token)).contains("doesn't check out"));
		assertTrue(refused(NOW + 8 * DAY, TOKEN, (id, version, token) -> lib.lease(id, "9.9.9", JAR, NOW + 8 * DAY, token)).contains("doesn't check out"), "for another version");
		assertTrue(refused(NOW + 8 * DAY, TOKEN, (id, version, token) -> lib.lease(id, version, JAR, NOW, token)).contains("doesn't check out"), "already run out");
		assertTrue(refused(NOW + 8 * DAY, TOKEN, (id, version, token) -> lib.lease(id, version, JAR, NOW + 8 * DAY, NOW + 400 * DAY, token, LeaseFixture.PLAYER)).contains("doesn't check out"), "for a year");
	}

	/** The sealed file damaged or swapped on disk: nothing loads, and the player is told to install it again. */
	@Test
	void aDamagedOrSwappedFileDoesntLoad() throws Exception {
		Path file = game.resolve("myriad/library/private").resolve(ID).resolve(V + ".sealed");
		byte[] sealed = Files.readAllBytes(file);
		sealed[sealed.length / 2] ^= 1;
		Files.write(file, sealed);
		assertTrue(refused(NOW, TOKEN, OFFLINE).contains("damaged"));
		Files.write(file, JAR);
		assertTrue(refused(NOW, TOKEN, OFFLINE).contains("damaged"), "a plain jar put in its place");
		byte[] other = "another jar entirely".getBytes(StandardCharsets.UTF_8);
		Files.write(file, lib.seal(other, lib.lease(ID, V, other, NOW, TOKEN)));
		assertTrue(refused(NOW, TOKEN, OFFLINE).contains("damaged"), "another jar, sealed properly, still isn't the one the lease names");
		Files.delete(file);
		assertTrue(refused(NOW, TOKEN, OFFLINE).contains("damaged"));
	}

	/** The release was withdrawn, or the API has forgotten this copy: said in the player's words. */
	@Test
	void otherRefusalsSayWhatToDo() {
		assertTrue(refused(NOW + 8 * DAY, TOKEN, says(404)).contains("isn't available any more"));
		assertTrue(refused(NOW + 8 * DAY, TOKEN, says(409)).contains("downloaded again"));
		assertNotNull(PrivateStore.lease(game, ID, V), "only lost access drops the lease");
	}

	/** Nothing a refusal says carries a token, a key or a path. */
	@Test
	void reasonsCarryNoSecrets() {
		for (String why : new String[] {refused(NOW + 8 * DAY, TOKEN, OFFLINE), refused(NOW, OTHER_TOKEN, OFFLINE), refused(NOW + 8 * DAY, TOKEN, says(403)), refused(NOW, null, null)}) {
			assertFalse(why.contains("myr_s_") || why.contains(game.toString()) || why.contains(TOKEN.substring(6)), why);
		}
	}
}
