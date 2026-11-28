package dev.myriadclient.impl.loader;

import dev.myriadclient.impl.update.DevKey;
import dev.myriadclient.impl.update.SignatureCheck.Sig;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.Signature;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * A Library of its own for tests: a throwaway root key, a lease key it certified, and what Myriad's API does with them
 * (seal a jar for a player, issue a lease for a session). Written apart from the code under test, so the two agree
 * only if both follow the format.
 */
public final class LeaseFixture {
	public static final long NOW = 1_800_000_000L, DAY = 24 * 3600;
	public static final String TOKEN = "myr_s_" + "t".repeat(43), OTHER_TOKEN = "myr_s_" + "u".repeat(43);
	public static final String PLAYER = "0123456789abcdef0123456789abcdef", OTHER_PLAYER = "fedcba9876543210fedcba9876543210";
	private static final SecureRandom RANDOM = new SecureRandom();

	public record Key(KeyPair pair, DevKey pub) {
		static Key make() {
			try {
				KeyPair pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
				byte[] der = pair.getPublic().getEncoded();
				return new Key(pair, new DevKey(Arrays.copyOfRange(der, der.length - 32, der.length)));
			} catch (Exception e) {
				throw new IllegalStateException(e);
			}
		}

		Sig sign(byte[] message) {
			try {
				Signature s = Signature.getInstance("Ed25519");
				s.initSign(pair.getPrivate());
				s.update(message);
				return new Sig(pub.id(), Base64.getUrlEncoder().withoutPadding().encodeToString(s.sign()));
			} catch (Exception e) {
				throw new IllegalStateException(e);
			}
		}
	}

	public final Key root = Key.make(), leaseKey = Key.make();
	public final byte[] contentKey = random(32);
	long certNotAfter = NOW + 300 * DAY;
	String certRole = "lease";
	/** Signs the certificate; the root unless a test says otherwise. */
	Key certSigner = root;

	public List<DevKey> roots() {
		return List.of(root.pub());
	}

	/** A lease as the API issues it: for {@code jar} as {@code id} {@code version}, a week from {@code issued}, for {@code token}'s session. */
	public Lease lease(String id, String version, byte[] jar, long issued, String token) {
		return lease(id, version, jar, issued, issued + 7 * DAY, token, PLAYER);
	}

	public Lease lease(String id, String version, byte[] jar, long issued, long expires, String token, String uuid) {
		try {
			byte[] salt = random(16);
			String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jar));
			byte[] aad = ("myriad-library-lease-key:1\n" + id + "\n" + version + "\n" + sha + "\n" + uuid + "\n").getBytes(StandardCharsets.US_ASCII);
			String wrapped = b64(gcm(hkdf(token.getBytes(StandardCharsets.US_ASCII), salt), contentKey, aad));
			Sig cert = certSigner.sign(("myriad-library-key:1\nkey=" + leaseKey.pub().text() + "\nrole=" + certRole + "\nnot-after=" + certNotAfter + "\n").getBytes(StandardCharsets.US_ASCII));
			Sig none = new Sig("0".repeat(16), "A".repeat(86));
			Lease unsigned = new Lease(id, version, jar.length, sha, uuid, issued, expires, b64(salt), wrapped, List.of(none), leaseKey.pub(), certNotAfter, List.of(cert));
			return resign(unsigned);
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	/** {@code l} with the lease key's signature on what it says now. */
	Lease resign(Lease l) {
		return new Lease(l.id(), l.version(), l.size(), l.sha256(), l.uuid(), l.issued(), l.expires(), l.salt(), l.key(), List.of(leaseKey.sign(l.bytes())), l.certKey(), l.certNotAfter(),
			l.certSignatures());
	}

	/** {@code jar} sealed for the release and player {@code lease} names. */
	public byte[] seal(byte[] jar, Lease lease) {
		try {
			byte[] aad = ("myriad-library-sealed:1\n" + lease.id() + "\n" + lease.version() + "\n" + lease.sha256() + "\n" + lease.uuid() + "\n").getBytes(StandardCharsets.US_ASCII);
			byte[] body = gcm(contentKey, jar, aad);
			byte[] out = new byte[5 + body.length];
			System.arraycopy("MYRS1".getBytes(StandardCharsets.US_ASCII), 0, out, 0, 5);
			System.arraycopy(body, 0, out, 5, body.length);
			return out;
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	static byte[] random(int n) {
		byte[] b = new byte[n];
		RANDOM.nextBytes(b);
		return b;
	}

	private static String b64(byte[] b) {
		return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
	}

	private static byte[] gcm(byte[] key, byte[] plain, byte[] aad) throws Exception {
		byte[] nonce = random(12);
		Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
		c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
		c.updateAAD(aad);
		byte[] ct = c.doFinal(plain);
		byte[] out = Arrays.copyOf(nonce, 12 + ct.length);
		System.arraycopy(ct, 0, out, 12, ct.length);
		return out;
	}

	private static byte[] hkdf(byte[] secret, byte[] salt) throws Exception {
		Mac mac = Mac.getInstance("HmacSHA256");
		mac.init(new SecretKeySpec(salt, "HmacSHA256"));
		byte[] prk = mac.doFinal(secret);
		mac.init(new SecretKeySpec(prk, "HmacSHA256"));
		mac.update("myriad-library-lease:1".getBytes(StandardCharsets.US_ASCII));
		return mac.doFinal(new byte[]{1});
	}

	/** A jar holding {@code entries} (text), in order. */
	static byte[] jar(Map<String, String> entries) {
		try {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			try (ZipOutputStream zip = new ZipOutputStream(out)) {
				for (Map.Entry<String, String> e : entries.entrySet()) {
					zip.putNextEntry(new ZipEntry(e.getKey()));
					zip.write(e.getValue().getBytes(StandardCharsets.UTF_8));
					zip.closeEntry();
				}
			}
			return out.toByteArray();
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	/** A plain addon's {@code fabric.mod.json}, with {@code extra} fields (JSON, each ending in a comma) put in. */
	static String modJson(String id, String version, String extra) {
		return "{\"schemaVersion\": 1, \"id\": \"" + id + "\", \"version\": \"" + version + "\", \"name\": \"Test Addon\", \"environment\": \"client\", " + extra
			+ "\"entrypoints\": {\"myriad\": [\"com.example.Addon\"]}}";
	}
}
