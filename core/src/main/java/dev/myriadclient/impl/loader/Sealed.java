package dev.myriadclient.impl.loader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * An invite-only addon's jar as Myriad's API hands it out and as it's kept on disk: {@code MYRS1}, a 12-byte nonce,
 * then the jar encrypted with AES-256-GCM under a key made for this player's copy, authenticated together with the
 * addon, version, jar hash and player it's for. It opens only with the content key a {@link Lease} carries.
 */
public final class Sealed {
	private static final byte[] MAGIC = "MYRS1".getBytes(StandardCharsets.US_ASCII);

	private Sealed() {
	}

	/**
	 * The jar inside {@code sealed}, for the release and player {@code lease} names. Refused unless every byte checks
	 * out and the jar is exactly the one the lease names (its size and SHA-256).
	 */
	public static byte[] open(byte[] sealed, byte[] contentKey, Lease lease) throws IOException {
		if (sealed.length < MAGIC.length + 12 + 16 || sealed.length > PrivateStore.MAX_JAR + 64) throw new IOException("not a sealed addon");
		for (int i = 0; i < MAGIC.length; i++) if (sealed[i] != MAGIC[i]) throw new IOException("not a sealed addon");
		byte[] jar;
		try {
			jar = Lease.gcmOpen(contentKey, sealed, MAGIC.length, lease.aad("myriad-library-sealed:1"));
		} catch (GeneralSecurityException e) {
			throw new IOException("it doesn't open with this lease");
		}
		if (jar.length != lease.size() || !sha256(jar).equals(lease.sha256())) throw new IOException("it isn't the jar its lease names");
		return jar;
	}

	static String sha256(byte[] data) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
}
