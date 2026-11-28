package dev.myriadclient.impl.loader;

import dev.myriadclient.impl.update.DevKey;
import dev.myriadclient.impl.update.SignatureCheck;
import dev.myriadclient.impl.update.SignatureCheck.Sig;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A lease on an invite-only addon, as Myriad's API issues it: for a while, this player may open the sealed jar of one
 * release. It's signed with the Library's lease key, which a Myriad root key certifies, so its dates can't be edited,
 * and it carries the jar's content key wrapped for the Myriad session it was issued to, so it opens nothing beside
 * another sign-in. The statement signed is written out from these fields, never taken as text:
 * <pre>
 * myriad-library-lease:1
 * id=my-addon
 * version=1.2.0
 * size=123456
 * sha256=&lt;64 lowercase hex&gt;
 * uuid=&lt;the player, 32 hex&gt;
 * issued=&lt;unix seconds&gt;
 * expires=&lt;unix seconds&gt;
 * salt=&lt;16 bytes, base64url&gt;
 * key=&lt;nonce, wrapped key and tag, base64url&gt;
 * </pre>
 *
 * <p>This keeps an invite-only addon's plain jar off the disk and makes a revoked invite count. It doesn't make the
 * addon impossible to copy: whoever can run it can, with effort, get at it.
 *
 * @param signatures the lease key's signature(s) on the statement
 * @param certKey the lease key
 * @param certNotAfter when the lease key's certificate ends (unix seconds)
 * @param certSignatures a root key's signature(s) on that certificate
 */
public record Lease(String id, String version, long size, String sha256, String uuid, long issued, long expires, String salt, String key,
	List<Sig> signatures, DevKey certKey, long certNotAfter, List<Sig> certSignatures) {
	/** No lease is believed for longer than this, whatever it says. */
	static final long MAX_LIFE = 8 * 24 * 3600;
	/** A clock this far behind a lease's issue time is taken to have been set back. */
	static final long CLOCK_SLACK = 24 * 3600;
	private static final String FILE_HEADER = "myriad-private-lease:1";
	private static final Pattern ID = Pattern.compile("[a-z][a-z0-9_-]{1,63}");
	private static final Pattern VERSION = Pattern.compile("[0-9A-Za-z.+-]{1,64}");
	private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
	private static final Pattern UUID = Pattern.compile("[0-9a-f]{32}");
	private static final Pattern SALT = Pattern.compile("[A-Za-z0-9_-]{22}");
	private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_-]{80}");
	private static final Pattern SIG_KEY = Pattern.compile("[0-9a-f]{16}");
	private static final Pattern SIG = Pattern.compile("[A-Za-z0-9_-]{86}");
	private static final Pattern TOKEN = Pattern.compile("myr_s_[A-Za-z0-9_-]{43}");

	/** What checking a lease found. */
	public enum Check {
		GOOD,
		/** Its time is up: a new one is needed. */
		EXPIRED,
		/** The clock reads earlier than the lease was issued. */
		CLOCK,
		/** Not a lease from Myriad's Library at all (or one that's been altered). */
		UNTRUSTED
	}

	public Lease {
		if (!ID.matcher(id).matches()) throw new IllegalArgumentException("not a mod id");
		if (!VERSION.matcher(version).matches() || version.equals(".") || version.equals("..")) throw new IllegalArgumentException("not a version");
		if (size <= 0 || size > PrivateStore.MAX_JAR) throw new IllegalArgumentException("not a size");
		if (!SHA256.matcher(sha256).matches()) throw new IllegalArgumentException("not a SHA-256");
		if (!UUID.matcher(uuid).matches()) throw new IllegalArgumentException("not a player");
		if (issued <= 0 || expires <= issued) throw new IllegalArgumentException("not a lease's dates");
		if (!SALT.matcher(salt).matches() || !KEY.matcher(key).matches()) throw new IllegalArgumentException("not a wrapped key");
		if (certNotAfter <= 0) throw new IllegalArgumentException("not a certificate");
		signatures = sigs(signatures);
		certSignatures = sigs(certSignatures);
	}

	private static List<Sig> sigs(List<Sig> in) {
		if (in.isEmpty() || in.size() > SignatureCheck.MAX_SIGNATURES) throw new IllegalArgumentException("not signed");
		for (Sig s : in) {
			if (!SIG_KEY.matcher(s.key()).matches() || !SIG.matcher(s.sig()).matches()) throw new IllegalArgumentException("not a signature");
		}
		return List.copyOf(in);
	}

	/** The statement the lease key signs. */
	public byte[] bytes() {
		return ascii("myriad-library-lease:1\nid=" + id + "\nversion=" + version + "\nsize=" + size + "\nsha256=" + sha256 + "\nuuid=" + uuid
			+ "\nissued=" + issued + "\nexpires=" + expires + "\nsalt=" + salt + "\nkey=" + key + "\n");
	}

	/** The lease key's certificate, as a root key signs it. */
	static byte[] certBytes(DevKey key, long notAfter) {
		return ascii("myriad-library-key:1\nkey=" + key.text() + "\nrole=lease\nnot-after=" + notAfter + "\n");
	}

	/** Whether this is a lease to act on at {@code now} (unix seconds), trusting only {@code roots}. */
	public Check check(long now, List<DevKey> roots) {
		if (SignatureCheck.signer(certBytes(certKey, certNotAfter), certSignatures, roots) == null) return Check.UNTRUSTED;
		if (SignatureCheck.signer(bytes(), signatures, List.of(certKey)) == null) return Check.UNTRUSTED;
		// A lease never outlasts the key that signed it, and is never longer than the Library makes them.
		if (expires > certNotAfter || expires - issued > MAX_LIFE) return Check.UNTRUSTED;
		if (now >= expires) return Check.EXPIRED;
		if (now < issued - CLOCK_SLACK) return Check.CLOCK;
		return Check.GOOD;
	}

	/**
	 * The sealed jar's content key, unwrapped with the Myriad session this lease was issued to. Fails for any other
	 * session, and for a lease whose release or player was changed.
	 */
	public byte[] contentKey(String sessionToken) throws GeneralSecurityException {
		if (!TOKEN.matcher(sessionToken).matches()) throw new GeneralSecurityException("not a session");
		byte[] wrapping = hkdf(ascii(sessionToken), Base64.getUrlDecoder().decode(salt), ascii("myriad-library-lease:1"));
		byte[] wrapped = Base64.getUrlDecoder().decode(key);
		return gcmOpen(wrapping, wrapped, 0, aad("myriad-library-lease-key:1"));
	}

	/** What the sealed jar and the wrapped key are each bound to: the release and the player. */
	byte[] aad(String kind) {
		return ascii(kind + "\n" + id + "\n" + version + "\n" + sha256 + "\n" + uuid + "\n");
	}

	/** AES-256-GCM: {@code in} from {@code from} is a 12-byte nonce, then the ciphertext and its tag. */
	static byte[] gcmOpen(byte[] key, byte[] in, int from, byte[] aad) throws GeneralSecurityException {
		if (key.length != 32 || in.length - from < 12 + 16) throw new GeneralSecurityException("cut short");
		Cipher c = Cipher.getInstance("AES/GCM/NoPadding", "SunJCE");
		c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, in, from, 12));
		c.updateAAD(aad);
		return c.doFinal(in, from + 12, in.length - from - 12);
	}

	/** HKDF-SHA256 (RFC 5869) for one 32-byte key. */
	private static byte[] hkdf(byte[] secret, byte[] salt, byte[] info) throws GeneralSecurityException {
		Mac mac = Mac.getInstance("HmacSHA256", "SunJCE");
		mac.init(new SecretKeySpec(salt, "HmacSHA256"));
		byte[] prk = mac.doFinal(secret);
		mac.init(new SecretKeySpec(prk, "HmacSHA256"));
		mac.update(info);
		return mac.doFinal(new byte[]{1});
	}

	private static byte[] ascii(String s) {
		return s.getBytes(StandardCharsets.US_ASCII);
	}

	// ---- as the API answers it, and as it's kept on disk ------------------------------------------------------------

	/** The lease in the API's answer ({@code {"lease": {...}, "signatures": [...], "cert": {...}}}). */
	public static Lease fromAnswer(String json) throws IOException {
		try {
			Map<String, Object> o = Json.object(json), l = Json.child(o, "lease"), c = Json.child(o, "cert");
			if (!"lease".equals(Json.text(c, "role"))) throw new IOException("not a lease key's certificate");
			DevKey certKey = DevKey.parse(Json.text(c, "key"));
			if (certKey == null) throw new IOException("not a key");
			return new Lease(Json.text(l, "id"), Json.text(l, "version"), Long.parseLong(Json.text(l, "size")), Json.text(l, "sha256"), Json.text(l, "uuid"),
				Long.parseLong(Json.text(l, "issued")), Long.parseLong(Json.text(l, "expires")), Json.text(l, "salt"), Json.text(l, "key"),
				sigsOf(Json.list(o, "signatures")), certKey, Long.parseLong(Json.text(c, "notAfter")), sigsOf(Json.list(c, "signatures")));
		} catch (RuntimeException e) {
			throw new IOException("Myriad's API answered oddly");
		}
	}

	private static List<Sig> sigsOf(List<Object> in) throws IOException {
		List<Sig> out = new ArrayList<>();
		for (Object s : in) {
			if (!(s instanceof Map<?, ?> m) || !(m.get("key") instanceof String k) || !(m.get("sig") instanceof String v)) throw new IOException("not a signature");
			out.add(new Sig(k, v));
		}
		return out;
	}

	/** The lease as a file: one {@code name=value} line each, signatures as {@code keyid:signature}. */
	public String text() {
		StringBuilder b = new StringBuilder(FILE_HEADER).append('\n');
		b.append("id=").append(id).append("\nversion=").append(version).append("\nsize=").append(size).append("\nsha256=").append(sha256).append("\nuuid=").append(uuid)
			.append("\nissued=").append(issued).append("\nexpires=").append(expires).append("\nsalt=").append(salt).append("\nkey=").append(key).append('\n');
		for (Sig s : signatures) b.append("sig=").append(s.key()).append(':').append(s.sig()).append('\n');
		b.append("cert-key=").append(certKey.text()).append("\ncert-not-after=").append(certNotAfter).append('\n');
		for (Sig s : certSignatures) b.append("cert-sig=").append(s.key()).append(':').append(s.sig()).append('\n');
		return b.toString();
	}

	/** A lease read back from {@link #text()}; anything else is refused. */
	public static Lease parse(String text) throws IOException {
		String[] lines = text.split("\n", -1);
		if (lines.length < 15 || lines.length > 13 + 2 * SignatureCheck.MAX_SIGNATURES || !lines[0].equals(FILE_HEADER) || !lines[lines.length - 1].isEmpty()) {
			throw new IOException("not a lease");
		}
		String[] names = {"id", "version", "size", "sha256", "uuid", "issued", "expires", "salt", "key"};
		try {
			String[] v = new String[names.length];
			int at = 1;
			for (int i = 0; i < names.length; i++) v[i] = field(lines[at++], names[i]);
			List<Sig> sigs = new ArrayList<>(), certSigs = new ArrayList<>();
			while (lines[at].startsWith("sig=")) sigs.add(sig(field(lines[at++], "sig")));
			DevKey certKey = DevKey.parse(field(lines[at++], "cert-key"));
			long notAfter = Long.parseLong(field(lines[at++], "cert-not-after"));
			while (at < lines.length - 1) certSigs.add(sig(field(lines[at++], "cert-sig")));
			if (certKey == null) throw new IOException("not a lease");
			return new Lease(v[0], v[1], Long.parseLong(v[2]), v[3], v[4], Long.parseLong(v[5]), Long.parseLong(v[6]), v[7], v[8], sigs, certKey, notAfter, certSigs);
		} catch (RuntimeException e) {
			throw new IOException("not a lease");
		}
	}

	private static String field(String line, String name) throws IOException {
		if (!line.startsWith(name + "=")) throw new IOException("not a lease");
		return line.substring(name.length() + 1);
	}

	private static Sig sig(String text) throws IOException {
		int colon = text.indexOf(':');
		if (colon < 0) throw new IOException("not a lease");
		return new Sig(text.substring(0, colon), text.substring(colon + 1));
	}

	@Override
	public String toString() {
		return "Lease[" + id + " " + version + " until " + expires + "]"; // never the wrapped key
	}

	/** Overwrites a key no longer needed, as far as the JVM lets us. */
	static void forget(byte[] secret) {
		Arrays.fill(secret, (byte) 0);
	}
}
