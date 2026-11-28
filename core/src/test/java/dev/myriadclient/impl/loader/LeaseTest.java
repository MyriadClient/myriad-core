package dev.myriadclient.impl.loader;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.myriadclient.impl.update.DevKey;
import dev.myriadclient.impl.update.RootKeys;
import dev.myriadclient.impl.update.SignatureCheck.Sig;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.List;

import static dev.myriadclient.impl.loader.LeaseFixture.DAY;
import static dev.myriadclient.impl.loader.LeaseFixture.NOW;
import static dev.myriadclient.impl.loader.LeaseFixture.TOKEN;
import static org.junit.jupiter.api.Assertions.*;

class LeaseTest {
	private static final byte[] JAR = "not really a jar".getBytes(StandardCharsets.UTF_8);
	private final LeaseFixture lib = new LeaseFixture();

	private Lease good() {
		return lib.lease("my-addon", "1.2.0", JAR, NOW, TOKEN);
	}

	/**
	 * What Myriad's API hands a player (a sealed jar and its lease, made by the API's own code and tests) reads, checks
	 * and opens here: the two sides spell every byte the same way.
	 */
	@Test
	void readsALeaseAndSealedJarTheApiMade() throws Exception {
		JsonObject f;
		try (var in = getClass().getResourceAsStream("/library/api-lease.json")) {
			f = JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
		}
		List<DevKey> roots = List.of(DevKey.parse(f.get("root").getAsString()));
		long now = f.get("now").getAsLong();
		String token = f.get("token").getAsString();
		byte[] jar = Base64.getDecoder().decode(f.get("jar").getAsString()), sealed = Base64.getDecoder().decode(f.get("sealed").getAsString());
		Lease lease = Lease.fromAnswer(f.get("answer").toString());
		assertEquals(Lease.Check.GOOD, lease.check(now, roots));
		assertEquals(Lease.Check.UNTRUSTED, lease.check(now, RootKeys.ALL), "a test Library's lease is nothing to Myriad's real root keys");
		assertEquals(7 * DAY, lease.expires() - lease.issued());
		assertArrayEquals(jar, Sealed.open(sealed, lease.contentKey(token), lease));
		assertEquals(lease, Lease.parse(lease.text()), "and it reads back from its file as it was");
		assertEquals(Lease.Check.GOOD, Lease.parse(lease.text()).check(now, roots));
	}

	/** A lease is good from its issue to its expiry, and not a second longer. */
	@Test
	void aLeaseIsGoodOnlyBetweenItsDates() {
		Lease l = good();
		assertEquals(Lease.Check.GOOD, l.check(NOW, lib.roots()));
		assertEquals(Lease.Check.GOOD, l.check(NOW + 7 * DAY - 1, lib.roots()));
		assertEquals(Lease.Check.EXPIRED, l.check(NOW + 7 * DAY, lib.roots()));
		assertEquals(Lease.Check.EXPIRED, l.check(NOW + 400 * DAY, lib.roots()));
	}

	/** Setting the computer's clock back to before the lease was issued doesn't make an old lease good again. */
	@Test
	void aClockSetBackBeforeTheLeaseIsRefused() {
		Lease l = good();
		assertEquals(Lease.Check.GOOD, l.check(NOW - 3600, lib.roots()), "an hour's drift is only drift");
		assertEquals(Lease.Check.CLOCK, l.check(NOW - 2 * DAY, lib.roots()));
	}

	/** A player edits the expiry (or anything else) in the lease file: it's no longer what the lease key signed. */
	@Test
	void anEditedLeaseIsntTrusted() throws IOException {
		Lease l = good();
		String text = l.text();
		assertEquals(Lease.Check.GOOD, Lease.parse(text).check(NOW, lib.roots()));
		for (String[] edit : new String[][] {
			{"expires=" + l.expires(), "expires=" + (l.expires() + 365 * DAY)}, {"issued=" + l.issued(), "issued=" + (l.issued() + 1)},
			{"uuid=" + l.uuid(), "uuid=" + LeaseFixture.OTHER_PLAYER}, {"version=1.2.0", "version=1.2.1"}, {"id=my-addon", "id=other-addon"},
			{"size=" + l.size(), "size=" + (l.size() + 1)}, {"sha256=" + l.sha256(), "sha256=" + "0".repeat(64)}, {"salt=" + l.salt(), "salt=" + "A".repeat(22)},
			{"key=" + l.key(), "key=" + "A".repeat(80)}}) {
			assertTrue(text.contains(edit[0]), edit[0]);
			assertEquals(Lease.Check.UNTRUSTED, Lease.parse(text.replace(edit[0], edit[1])).check(NOW, lib.roots()), edit[1]);
		}
	}

	/** Trust starts at Myriad's root keys alone: a lease key nobody certified, or certified by someone else, signs nothing. */
	@Test
	void theLeaseKeyMustBeCertifiedByARootKey() {
		assertEquals(Lease.Check.UNTRUSTED, good().check(NOW, RootKeys.ALL), "another Library's root");
		assertEquals(Lease.Check.UNTRUSTED, good().check(NOW, List.of()), "no roots, no trust");
		lib.certSigner = LeaseFixture.Key.make();
		assertEquals(Lease.Check.UNTRUSTED, good().check(NOW, lib.roots()), "a certificate signed by a stranger");
		lib.certSigner = lib.leaseKey;
		assertEquals(Lease.Check.UNTRUSTED, good().check(NOW, lib.roots()), "a lease key vouching for itself");
	}

	/** An index, listing or version key (certified for that role) can't sign leases: the certificate's role is part of what's signed. */
	@Test
	void aKeyCertifiedForAnotherRoleSignsNoLeases() {
		for (String role : new String[] {"index", "listing", "version"}) {
			lib.certRole = role;
			assertEquals(Lease.Check.UNTRUSTED, good().check(NOW, lib.roots()), role);
		}
	}

	/** A stolen lease key can't issue leases that outlast its certificate, or that last for years. */
	@Test
	void noLeaseOutlastsItsCertificateOrAWeekOrSo() {
		lib.certNotAfter = NOW + 3 * DAY;
		assertEquals(Lease.Check.UNTRUSTED, good().check(NOW, lib.roots()), "expires after the certificate does");
		assertEquals(Lease.Check.GOOD, lib.lease("my-addon", "1.2.0", JAR, NOW, NOW + 3 * DAY, TOKEN, LeaseFixture.PLAYER).check(NOW, lib.roots()));
		lib.certNotAfter = NOW + 300 * DAY;
		assertEquals(Lease.Check.UNTRUSTED, lib.lease("my-addon", "1.2.0", JAR, NOW, NOW + 100 * DAY, TOKEN, LeaseFixture.PLAYER).check(NOW, lib.roots()), "a hundred days");
	}

	/** A lease copied to someone else (or kept after signing in again) opens nothing: its key is wrapped for one session. */
	@Test
	void theKeyOpensOnlyWithTheSessionItWasIssuedTo() throws Exception {
		Lease l = good();
		assertArrayEquals(lib.contentKey, l.contentKey(TOKEN));
		assertThrows(GeneralSecurityException.class, () -> l.contentKey(LeaseFixture.OTHER_TOKEN));
		assertThrows(GeneralSecurityException.class, () -> l.contentKey("not-a-session"));
		assertThrows(GeneralSecurityException.class, () -> l.contentKey(""));
		// And the wrapped key is bound to the release and player the lease names.
		Lease moved = lib.resign(new Lease(l.id(), "9.9.9", l.size(), l.sha256(), l.uuid(), l.issued(), l.expires(), l.salt(), l.key(), l.signatures(), l.certKey(), l.certNotAfter(), l.certSignatures()));
		assertEquals(Lease.Check.GOOD, moved.check(NOW, lib.roots()), "even signed by the lease key itself");
		assertThrows(GeneralSecurityException.class, () -> moved.contentKey(TOKEN));
	}

	/** A lease never prints its wrapped key (logs, crash reports). */
	@Test
	void aLeaseDoesntPrintItsKey() {
		Lease l = good();
		assertFalse(l.toString().contains(l.key()));
		assertFalse(l.toString().contains(l.salt()));
	}

	/** Anything that isn't exactly a lease file is refused whole: nothing is guessed at. */
	@Test
	void oddLeaseFilesAreRefused() {
		String text = good().text();
		assertThrows(IOException.class, () -> Lease.parse(""));
		assertThrows(IOException.class, () -> Lease.parse("{}"));
		assertThrows(IOException.class, () -> Lease.parse(text.replace("myriad-private-lease:1", "myriad-private-lease:2")));
		assertThrows(IOException.class, () -> Lease.parse(text + "extra=1\n"));
		assertThrows(IOException.class, () -> Lease.parse(text.substring(0, text.length() - 1)), "cut short");
		assertThrows(IOException.class, () -> Lease.parse(text.replace("\n", "\r\n")));
		assertThrows(IOException.class, () -> Lease.parse(text.replaceFirst("\nsig=[^\n]*", "")), "no signature");
		assertThrows(IOException.class, () -> Lease.parse(text.replaceFirst("\ncert-sig=[^\n]*", "")), "no certificate signature");
		assertThrows(IOException.class, () -> Lease.parse(text.replace("id=my-addon", "id=../../mods")));
		assertThrows(IOException.class, () -> Lease.parse(text.replace("version=1.2.0", "version=..")));
		assertThrows(IOException.class, () -> Lease.parse(text.replace("size=" + JAR.length, "size=-1")));
		assertThrows(IOException.class, () -> Lease.parse(text.replace("version=1.2.0\n", "version=1.2.0\nversion=1.2.1\n")));
	}

	/** The API's answer is read strictly too: a certificate that doesn't say it's a lease key's, or junk, is no lease. */
	@Test
	void oddAnswersFromTheApiAreRefused() throws Exception {
		Lease l = good();
		String answer = answer(l, "lease");
		assertEquals(l, Lease.fromAnswer(answer));
		assertThrows(IOException.class, () -> Lease.fromAnswer(answer(l, "index")));
		assertThrows(IOException.class, () -> Lease.fromAnswer("[]"));
		assertThrows(IOException.class, () -> Lease.fromAnswer("{\"lease\": 5}"));
		assertThrows(IOException.class, () -> Lease.fromAnswer(answer.replace("\"expires\":" + l.expires(), "\"expires\":\"soon\"")));
		assertThrows(IOException.class, () -> Lease.fromAnswer(answer.replace("\"signatures\":[{", "\"signatures\":[5,{")));
	}

	private static String answer(Lease l, String role) {
		return "{\"lease\":{\"id\":\"" + l.id() + "\",\"version\":\"" + l.version() + "\",\"sha256\":\"" + l.sha256() + "\",\"uuid\":\"" + l.uuid() + "\",\"size\":" + l.size()
			+ ",\"issued\":" + l.issued() + ",\"expires\":" + l.expires() + ",\"salt\":\"" + l.salt() + "\",\"key\":\"" + l.key() + "\"},\"signatures\":" + sigs(l.signatures())
			+ ",\"cert\":{\"key\":\"" + l.certKey().text() + "\",\"role\":\"" + role + "\",\"notAfter\":" + l.certNotAfter() + ",\"signatures\":" + sigs(l.certSignatures()) + "}}";
	}

	private static String sigs(List<Sig> sigs) {
		return "[" + String.join(",", sigs.stream().map(s -> "{\"key\":\"" + s.key() + "\",\"sig\":\"" + s.sig() + "\"}").toList()) + "]";
	}
}
