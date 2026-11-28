package dev.myriadclient.impl.update;

import dev.myriadclient.impl.MyriadApi;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * This game's view of the Myriad Library: the last index that checked out (kept in {@code myriad/updates}, so Browse and
 * Library updates work offline until it expires), what's remembered so no later index can take it backwards
 * ({@link LibraryState}), and which addons are pinned to the Library. The index is fetched only when Browse opens or
 * updates are checked, as one file: what's searched for never leaves the game. Signed in, the player's private index
 * (the unlisted invite-only addons a code let them into) is read beside it and merged in; it's kept only in memory.
 */
final class LibraryClient {
	private static final Logger LOG = LoggerFactory.getLogger("Myriad/Library");
	private final Path stateFile, cacheFile;
	private LibraryState state;
	private LibraryIndex.@Nullable Index index;
	private @Nullable String problem;
	/** The session to read the private index with (null: signed out). */
	private volatile java.util.function.Supplier<@Nullable String> session = () -> null;
	/** The player's unlisted addons, from their private index, and when that stops counting. */
	private List<LibraryIndex.Entry> unlisted = List.of();
	private long unlistedIssued, unlistedExpires;
	private @Nullable CompletableFuture<LibraryIndex.Index> loading;

	LibraryClient(Path dir) {
		this.stateFile = dir.resolve("library.json");
		this.cacheFile = dir.resolve("library-index.json");
		this.state = LibraryState.read(stateFile);
		if (Files.isRegularFile(cacheFile)) {
			try {
				index = LibraryIndex.verify(Files.readString(cacheFile, StandardCharsets.UTF_8), state, now(), roots()).index();
			} catch (IOException e) {
				LOG.info("The saved Library index doesn't check out any more: {}", e.getMessage());
			}
		}
	}

	/** Myriad's root keys; with {@code -Dmyriad.dev}, also a test key from {@code -Dmyriad.library.testRoot}. */
	static List<DevKey> roots() {
		return RootKeys.trusted();
	}

	/** Reads the private index with {@code token}'s session from now on. */
	void session(java.util.function.Supplier<@Nullable String> token) {
		this.session = token;
	}

	/** The index, with the player's unlisted addons merged in while their private index counts. */
	synchronized LibraryIndex.@Nullable Index index() {
		// Signed out: the unlisted addons are gone at once, not at the next read.
		if (unlisted.isEmpty() || now() >= unlistedExpires || session.get() == null) return index;
		List<LibraryIndex.Entry> all = new ArrayList<>(index == null ? List.of() : index.entries());
		java.util.Set<String> listed = new java.util.HashSet<>();
		for (LibraryIndex.Entry e : all) listed.add(e.listing().id());
		for (LibraryIndex.Entry e : unlisted) if (listed.add(e.listing().id())) all.add(e);
		return index == null ? new LibraryIndex.Index(unlistedIssued, unlistedExpires, List.copyOf(all)) : new LibraryIndex.Index(index.issued(), index.expires(), List.copyOf(all));
	}

	/** Whether {@code id} is one of the player's unlisted addons (its icon and details come with the session too). */
	synchronized boolean unlisted(String id) {
		if (session.get() == null) return false;
		for (LibraryIndex.Entry e : unlisted) if (e.listing().id().equals(id)) return true;
		return false;
	}

	/** Forgets the private index (signed out). */
	synchronized void forgetUnlisted() {
		unlisted = List.of();
	}

	/**
	 * Reads the player's private index, when signed in: the unlisted addons a code let them into. Any failure keeps what
	 * was there (or nothing); the public index never depends on it.
	 */
	private CompletableFuture<Void> refreshUnlisted() {
		String token = session.get();
		if (token == null) {
			forgetUnlisted();
			return CompletableFuture.completedFuture(null);
		}
		URI uri = URI.create(MyriadApi.API + "/v1/library/private/index.json");
		if (Fetch.refused(uri) != null) return CompletableFuture.completedFuture(null);
		return Fetch.bytes(uri, LibraryIndex.MAX_INDEX, token, "application/json").thenAccept(bytes -> {
			LibraryState seen;
			synchronized (this) {
				seen = state.copy();
			}
			try {
				LibraryIndex.Index mine = LibraryIndex.verifyPrivate(new String(bytes, StandardCharsets.UTF_8), seen, now(), roots());
				// Only invite-only addons: a private index can't slip anything else in under the session.
				List<LibraryIndex.Entry> kept = mine.entries().stream().filter(LibraryIndex.Entry::invite).toList();
				synchronized (this) {
					unlisted = kept;
					unlistedIssued = mine.issued();
					unlistedExpires = mine.expires();
				}
			} catch (IOException e) {
				LOG.warn("The private Library index was refused: {}", e.getMessage());
			}
		}).exceptionally(err -> {
			LOG.info("Couldn't read the private Library index now: {}", UpdateManager.reasonOf(err));
			return null;
		});
	}

	/** Why the last refresh failed, or null. */
	synchronized @Nullable String problem() {
		return problem;
	}

	synchronized boolean loading() {
		return loading != null && !loading.isDone();
	}

	/** Fetches the index again (asking only for changes); the future fails when there's no usable index at all. */
	synchronized CompletableFuture<LibraryIndex.Index> refresh() {
		if (loading != null && !loading.isDone()) return loading;
		URI uri = URI.create(MyriadApi.API + "/v1/index.json");
		String why = Fetch.refused(uri);
		if (why != null) return CompletableFuture.failedFuture(new IOException(why));
		String etag = index != null ? state.etag : null;
		boolean have = index != null;
		loading = Fetch.conditional(uri, LibraryIndex.MAX_INDEX, etag, "application/json").thenApply(got -> {
			LibraryState seen;
			synchronized (this) {
				seen = state.copy();
			}
			try {
				// Checked outside the lock: the game asks for the index from the render thread, and checking a large one
				// takes a while.
				boolean unchanged = got.status() == 304 && have;
				String text = unchanged ? Files.readString(cacheFile, StandardCharsets.UTF_8) : new String(got.body(), StandardCharsets.UTF_8);
				LibraryIndex.Verified v = LibraryIndex.verify(text, seen, now(), roots());
				synchronized (this) {
					if (!unchanged) {
						v.state().etag = got.etag();
						// Pins may have changed while it was being checked: those are the player's, keep them.
						v.state().pins.clear();
						v.state().pins.addAll(state.pins);
						state = v.state();
						save(text);
					}
					index = v.index();
					problem = index.stale() ? "The Library's information is out of date; nothing is installed from it until it's fresh" : null;
					return index;
				}
			} catch (IOException e) {
				synchronized (this) {
					problem = e.getMessage();
					LOG.warn("The Library index was refused: {}", e.getMessage());
					if (index != null) return index;
				}
				throw new java.util.concurrent.CompletionException(e);
			}
		}).exceptionally(err -> {
			synchronized (this) {
				if (problem == null) problem = UpdateManager.reasonOf(err);
				if (index != null) return index;
			}
			throw err instanceof java.util.concurrent.CompletionException c ? c : new java.util.concurrent.CompletionException(err);
		}).thenCompose(i -> refreshUnlisted().thenApply(v -> index())).exceptionallyCompose(err -> refreshUnlisted().thenCompose(v -> {
			LibraryIndex.Index merged = index();
			return merged != null ? CompletableFuture.completedFuture(merged) : CompletableFuture.failedFuture(err);
		}));
		return loading;
	}

	private void save(String text) {
		try {
			Files.createDirectories(cacheFile.getParent());
			Path tmp = cacheFile.resolveSibling(cacheFile.getFileName() + ".tmp");
			Files.writeString(tmp, text, StandardCharsets.UTF_8);
			try {
				Files.move(tmp, cacheFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(tmp, cacheFile, StandardCopyOption.REPLACE_EXISTING);
			}
		} catch (IOException e) {
			LOG.warn("Could not save the Library index: {}", e.getMessage());
		}
		state.write(stateFile);
	}

	synchronized boolean pinned(String id) {
		return state.pins.contains(id);
	}

	/** Pins {@code id}: from now on it updates only through the Library. Never Myriad itself, which has its own keys. */
	synchronized void pin(String id) {
		if (Names.isId(id) && !id.equals("myriad") && state.pins.add(id)) state.write(stateFile);
	}

	/** Unpins {@code id} (the player's choice): it updates from its own source again. */
	synchronized void unpin(String id) {
		if (state.pins.remove(id)) state.write(stateFile);
	}

	/** The listed release with exactly this jar, or null: what a badge needs (never the id alone). */
	synchronized LibraryIndex.@Nullable Entry vouching(String id, String sha256) {
		if (index == null) return null;
		LibraryIndex.Entry e = index.entry(id);
		if (e == null) return null;
		for (LibraryIndex.Offered o : e.versions()) if (o.version().sha256().equals(sha256)) return e;
		return null;
	}

	private static long now() {
		return System.currentTimeMillis() / 1000;
	}
}
