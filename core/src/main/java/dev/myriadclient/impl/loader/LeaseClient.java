package dev.myriadclient.impl.loader;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Asks Myriad's API for a lease on an invite-only release the player has downloaded. Plain JDK, so it also works
 * before the game's libraries are up. The session token goes only to the API's own address (https, or a local one
 * in a dev build), and a redirect is never followed.
 */
public final class LeaseClient {
	private static final int MAX_ANSWER = 16 * 1024;
	private static final Set<String> LOCAL = Set.of("localhost", "127.0.0.1", "[::1]", "::1");

	/** The API said no: 401 (not signed in), 403 (no access), 404 (no such release), 409 (download it first). */
	public static final class Refused extends IOException {
		private final int status;

		Refused(int status) {
			super("HTTP " + status);
			this.status = status;
		}

		public int status() {
			return status;
		}
	}

	private LeaseClient() {
	}

	/** A fresh lease, or {@link Refused} with the API's answer, or an IOException when it couldn't be asked in {@code limit}. */
	public static Lease renew(String api, String id, String version, String token, Duration limit) throws IOException {
		URI uri;
		try {
			uri = URI.create(api + "/v1/library/private/" + id + "/" + version + "/lease");
		} catch (IllegalArgumentException e) {
			throw new IOException("not a web address");
		}
		String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
		boolean local = scheme.equals("http") && uri.getHost() != null && LOCAL.contains(uri.getHost().toLowerCase(Locale.ROOT)) && Boolean.getBoolean("myriad.dev");
		if (uri.getHost() == null || uri.getUserInfo() != null || !(scheme.equals("https") || local)) throw new IOException("only https addresses are taken");
		try (HttpClient client = HttpClient.newBuilder().connectTimeout(limit).followRedirects(HttpClient.Redirect.NEVER).build()) {
			HttpRequest req = HttpRequest.newBuilder(uri).timeout(limit).header("User-Agent", "Myriad (Minecraft client)").header("Accept", "application/json")
				.header("Authorization", "Bearer " + token).POST(HttpRequest.BodyPublishers.noBody()).build();
			long deadline = System.nanoTime() + limit.toNanos();
			HttpResponse<InputStream> res = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
			try (InputStream body = res.body()) {
				if (res.statusCode() != 200) {
					if (Set.of(401, 403, 404, 409).contains(res.statusCode())) throw new Refused(res.statusCode());
					throw new IOException("Myriad's API answered " + res.statusCode());
				}
				// The request's timeout ends at the headers: a body that stalls after them is cut off at the same deadline,
				// so the game never waits on it longer than it was given.
				CompletableFuture<Void> cutoff = CompletableFuture.runAsync(() -> {
					try {
						body.close();
					} catch (IOException ignored) {
						// It's being abandoned anyway.
					}
				}, CompletableFuture.delayedExecutor(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
				byte[] bytes;
				try {
					bytes = body.readNBytes(MAX_ANSWER + 1);
				} catch (IOException e) {
					throw cutoff.isDone() ? new IOException("Myriad's API took too long to answer") : e;
				} finally {
					cutoff.cancel(false);
				}
				if (cutoff.isDone() && !cutoff.isCancelled()) throw new IOException("Myriad's API took too long to answer");
				if (bytes.length > MAX_ANSWER) throw new IOException("the answer is larger than it should be");
				return Lease.fromAnswer(new String(bytes, StandardCharsets.UTF_8));
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException("interrupted");
		}
	}
}
