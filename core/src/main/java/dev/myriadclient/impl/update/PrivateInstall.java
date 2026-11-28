package dev.myriadclient.impl.update;

import dev.myriadclient.api.util.Async;
import dev.myriadclient.impl.MyriadApi;
import dev.myriadclient.impl.loader.Lease;
import dev.myriadclient.impl.loader.LeaseClient;
import dev.myriadclient.impl.loader.PrivateStore;
import dev.myriadclient.impl.loader.Sealed;

import java.io.IOException;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Fetching an invite-only release from Myriad's API: the jar sealed for this player, then a lease, with the Myriad
 * session (sent to the API alone). The jar is opened in memory and handed on to the same checks every Library
 * install and update passes; only the sealed bytes and the lease are ever kept ({@link PrivateStore}).
 */
final class PrivateInstall {
	/** What the sealing adds to a jar: its marker, nonce and tag. */
	private static final int SEAL_OVERHEAD = 5 + 12 + 16;

	/** A release fetched and opened: the jar (in memory only), and what's kept of it. */
	record Got(byte[] jar, byte[] sealed, Lease lease) {
		LinkInstall.Kept kept() {
			return new LinkInstall.Kept(sealed, lease.text());
		}
	}

	private PrivateInstall() {
	}

	/** A lease for {@code id} {@code version}, asked for off the render thread. Fails with {@link LeaseClient.Refused} when the API says no. */
	static CompletableFuture<Lease> lease(String id, String version, String token) {
		return CompletableFuture.supplyAsync(() -> {
			try {
				return LeaseClient.renew(MyriadApi.API, id, version, token, Duration.ofSeconds(30));
			} catch (IOException e) {
				throw new CompletionException(e);
			}
		}, Async.executor());
	}

	/**
	 * The release the signed index names ({@code size}, {@code sha256}), sealed and with a lease that opens it now.
	 * Fails unless the lease is one Myriad's Library made for exactly this release and the jar inside is exactly it.
	 */
	static CompletableFuture<Got> fetch(String id, String version, long size, String sha256, String token, List<DevKey> roots) {
		if (size <= 0 || size > PrivateStore.MAX_JAR) return CompletableFuture.failedFuture(new IOException("the release lists a size Myriad won't download"));
		return Fetch.bytes(URI.create(LibraryIndex.privateUrl(id, version)), size + SEAL_OVERHEAD, token, "application/octet-stream")
			.thenCompose(sealed -> lease(id, version, token).thenApply(lease -> open(id, version, size, sha256, sealed, lease, token, System.currentTimeMillis() / 1000, roots)));
	}

	static Got open(String id, String version, long size, String sha256, byte[] sealed, Lease lease, String token, long now, List<DevKey> roots) {
		if (!lease.id().equals(id) || !lease.version().equals(version) || lease.size() != size || !lease.sha256().equals(sha256)) {
			throw new CompletionException(new IOException("the lease is for another release than the Library lists"));
		}
		if (lease.check(now, roots) != Lease.Check.GOOD) throw new CompletionException(new IOException("the lease isn't one Myriad's Library made, or is out of date"));
		byte[] key;
		try {
			key = lease.contentKey(token);
		} catch (GeneralSecurityException | RuntimeException e) {
			throw new CompletionException(new IOException("the lease doesn't open with your sign-in"));
		}
		try {
			return new Got(Sealed.open(sealed, key, lease), sealed, lease);
		} catch (IOException e) {
			throw new CompletionException(new IOException("the download doesn't open: " + e.getMessage()));
		}
	}
}
