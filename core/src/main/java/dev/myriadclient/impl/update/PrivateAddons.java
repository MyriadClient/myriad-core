package dev.myriadclient.impl.update;

import dev.myriadclient.api.Myriad;
import dev.myriadclient.api.addon.Addon;
import dev.myriadclient.api.service.Notifications;
import dev.myriadclient.api.util.Async;
import dev.myriadclient.impl.loader.Lease;
import dev.myriadclient.impl.loader.LeaseClient;
import dev.myriadclient.impl.loader.MemoryAddons;
import dev.myriadclient.impl.loader.PrivateStore;
import net.fabricmc.loader.api.FabricLoader;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Invite-only Library addons once the game is up: what {@link UpdateManager} does differently for them. They're kept
 * sealed for this player outside the mods folder ({@link PrivateStore}) and loaded from memory at the next start
 * ({@link MemoryAddons}), so here an install or update keeps a sealed copy rather than writing a jar, removal is a
 * mark cleared at the next start, and each addon's lease is renewed while the player still has access.
 *
 * <p>This keeps the plain jar off the disk and makes a revoked invite count. It isn't copy protection.
 */
final class PrivateAddons {
	private static final Logger LOG = LoggerFactory.getLogger("Myriad/Updates");

	/** What this needs of the update manager. */
	interface Host {
		void toast(String title, String message, Notifications.Level level);

		String name(String id);

		/** The SHA-256 of the jar {@code a} was loaded from, or null. */
		@Nullable String jarHash(Addon a);

		/** {@code id} is gone: its Library pin, saved token and auto update go with it. */
		void forget(String id);

		/** What's wrong with {@code jar} as {@code offered} of {@code entry}, by every check a Library install makes, or null. */
		@Nullable String libraryProblem(LibraryIndex.Entry entry, LibraryIndex.Offered offered, byte[] jar);
	}

	private final LibraryAccount account;
	private final LibraryClient library;
	private final UpdateInstaller installer;
	private final Host host;
	/** Invite-only addons still loaded from a jar in mods that are now kept sealed instead: their jar leaves mods at exit. */
	private final Set<String> moving = ConcurrentHashMap.newKeySet();
	/** Invite-only addons whose lease is being asked for (or their copy fetched again) right now. */
	private final Set<String> renewing = ConcurrentHashMap.newKeySet();

	PrivateAddons(LibraryAccount account, LibraryClient library, UpdateInstaller installer, Host host) {
		this.account = account;
		this.library = library;
		this.installer = installer;
		this.host = host;
	}

	private static Path gameDir() {
		return FabricLoader.getInstance().getGameDir();
	}

	/** Whether {@code id} was loaded from memory this launch. */
	static boolean inMemory(String id) {
		return MemoryAddons.loaded().containsKey(id);
	}

	/** Where {@code id}'s sealed copy is kept (a folder, never a jar). */
	static Path placeOf(String id) {
		return PrivateStore.root(gameDir()).resolve(id);
	}

	/** The invite-only addons kept here, with the version each loads. */
	Map<String, String> kept() {
		return PrivateStore.installed(gameDir());
	}

	/** Whether {@code id}'s jar is leaving the mods folder because it's kept sealed now (not because it's being removed). */
	boolean moving(String id) {
		return moving.contains(id);
	}

	boolean removing(String id) {
		return PrivateStore.removing(gameDir(), id) != null;
	}

	/** Marks {@code id} to be cleared out at the next start, under {@code name}; null takes that back. */
	void setRemoving(String id, @Nullable String name) throws IOException {
		PrivateStore.setRemoving(gameDir(), id, name);
	}

	/** Deletes the sealed copy of {@code id}, which isn't loaded, now. */
	void removeKept(String id) throws IOException {
		if (inMemory(id)) throw new IOException("it's loaded: remove it from its card");
		PrivateStore.remove(gameDir(), id);
		MemoryAddons.forget(id);
		host.forget(id);
	}

	/** Keeps a newly installed addon's sealed copy; it loads at the next start. */
	void keep(String id, String version, LinkInstall.Kept kept) throws IOException {
		PrivateStore.install(gameDir(), id, version, kept.sealed(), kept.lease());
		MemoryAddons.forget(id);
	}

	/**
	 * Keeps an update's sealed copy in place of the version kept now. {@code jar}: the jar in mods {@code addon} still
	 * runs from when an older Myriad installed it; it leaves when the game exits.
	 */
	void keepUpdate(Addon addon, String version, LinkInstall.Kept kept, @Nullable Path jar) throws IOException {
		PrivateStore.install(gameDir(), addon.id(), version, kept.sealed(), kept.lease());
		if (jar != null && moving.add(addon.id())) installer.remove(addon.id(), addon.name(), addon.version(), jar);
	}

	/** Once addons are loaded: says what was cleared out, and holds what's loaded from memory to the Library. */
	void started() {
		// Invite-only addons removed last session were cleared out before anything loaded.
		Map<String, String> cleared = MemoryAddons.removed();
		if (!cleared.isEmpty()) {
			host.toast("Removed", String.join(", ", cleared.values()), Notifications.Level.SUCCESS);
			cleared.keySet().forEach(host::forget);
		}
		// One that moved out of the mods folder leaves no plain copy behind in updates/old either. And an addon loaded
		// from memory came from the Library and updates only through it, however its files got here.
		for (String id : MemoryAddons.loaded().keySet()) {
			installer.forgetOld(id);
			if (!library.pinned(id)) library.pin(id);
		}
	}

	/** Moves each loaded invite-only addon's latest-seen time on to now (see {@link MemoryAddons#SEEN_SLACK}). */
	void markSeen() {
		long now = System.currentTimeMillis() / 1000;
		for (String id : MemoryAddons.loaded().keySet()) {
			try {
				PrivateStore.saw(gameDir(), id, now);
			} catch (IOException ignored) {
				// Tried again in a minute.
			}
		}
	}

	/**
	 * Asks for a new lease on every invite-only addon kept here, so each keeps loading for another week whether or not
	 * the next start is online. An addon the player no longer has access to gets none: its lease is dropped, and it stops
	 * loading at the next start. Does nothing signed out.
	 */
	void renewLeases() {
		String token = account.token();
		if (token == null) return;
		for (Map.Entry<String, String> kept : PrivateStore.installed(gameDir()).entrySet()) {
			String id = kept.getKey(), version = kept.getValue();
			if (PrivateStore.removing(gameDir(), id) != null || !renewing.add(id)) continue;
			PrivateInstall.lease(id, version, token).thenCompose(lease -> {
				if (!lease.id().equals(id) || !lease.version().equals(version) || lease.check(System.currentTimeMillis() / 1000, LibraryClient.roots()) != Lease.Check.GOOD) {
					throw new CompletionException(new IOException("the lease doesn't check out"));
				}
				try {
					PrivateStore.putLease(gameDir(), id, version, lease.text());
				} catch (IOException e) {
					throw new CompletionException(e);
				}
				MemoryAddons.restored(id);
				return CompletableFuture.<Void>completedFuture(null);
			}).exceptionallyCompose(err -> {
				Throwable cause = err;
				while (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
				if (!(cause instanceof LeaseClient.Refused refused)) {
					LOG.info("Couldn't renew {}'s lease now: {}", id, UpdateManager.reasonOf(err));
					return CompletableFuture.completedFuture(null);
				}
				switch (refused.status()) {
					case 401 -> account.refresh();
					case 403 -> {
						String why = MemoryAddons.refusal(403);
						try {
							PrivateStore.dropLease(gameDir(), id, version, why);
						} catch (IOException e) {
							LOG.warn("Couldn't drop {}'s lease: {}", id, e.toString());
						}
						if (inMemory(id)) Async.onRenderThread(() -> host.toast("Access ended", host.name(id) + " won't load from the next start: " + why, Notifications.Level.WARNING));
					}
					case 409 -> {
						// The API has forgotten this copy's key (access was taken away and given back): fetched afresh.
						return refetch(id, version, token);
					}
					default -> LOG.info("{} {} isn't in the Library any more; an update replaces it", id, version);
				}
				return CompletableFuture.completedFuture(null);
			}).whenComplete((v, err) -> {
				renewing.remove(id);
				if (err != null) LOG.info("Couldn't renew {}'s lease now: {}", id, UpdateManager.reasonOf(err));
			});
		}
	}

	/** Fetches the sealed copy of {@code id} {@code version} again, checked against the Library like an install. */
	private CompletableFuture<Void> refetch(String id, String version, String token) {
		LibraryIndex.Index index = library.index();
		LibraryIndex.Entry e = index == null || index.stale() ? null : index.entry(id);
		LibraryIndex.Offered o = e == null ? null : e.versions().stream().filter(x -> x.version().version().equals(version)).findFirst().orElse(null);
		if (o == null || !e.invite()) return CompletableFuture.completedFuture(null);
		return PrivateInstall.fetch(id, version, o.version().size(), o.version().sha256(), token, LibraryClient.roots()).thenAccept(got -> {
			// Every check an install makes (the developer's signature included), not only the listed hash.
			String why = host.libraryProblem(e, o, got.jar());
			if (why != null) throw new CompletionException(new IOException(why));
			try {
				PrivateStore.install(gameDir(), id, version, got.sealed(), got.lease().text());
			} catch (IOException ex) {
				throw new CompletionException(ex);
			}
			MemoryAddons.restored(id);
		});
	}

	/**
	 * An invite-only addon still loaded from a jar in mods (installed by an older Myriad) is fetched sealed and kept
	 * that way; its jar leaves the mods folder when the game exits, and from the next start it loads from memory.
	 * Only for exactly the jar the Library lists, with the account signed in.
	 */
	void moveOutOfMods() {
		String token = account.token();
		LibraryIndex.Index index = library.index();
		if (token == null || index == null || index.stale()) return;
		for (Addon a : Myriad.addons()) {
			Path jar = UpdateManager.jarOf(a);
			LibraryIndex.Entry e = index.entry(a.id());
			String sha = jar == null ? null : host.jarHash(a);
			if (jar == null || e == null || !e.invite() || !library.pinned(a.id()) || sha == null || installer.removing(a.id()) || moving.contains(a.id())) continue;
			LibraryIndex.Offered o = e.versions().stream().filter(x -> x.version().version().equals(a.version()) && x.version().sha256().equals(sha)).findFirst().orElse(null);
			if (o == null || PrivateStore.installed(gameDir()).containsKey(a.id()) || !moving.add(a.id())) continue;
			PrivateInstall.fetch(a.id(), a.version(), o.version().size(), sha, token, LibraryClient.roots()).thenAccept(got -> {
				try {
					PrivateStore.install(gameDir(), a.id(), a.version(), got.sealed(), got.lease().text());
					installer.remove(a.id(), a.name(), a.version(), jar);
				} catch (IOException ex) {
					throw new CompletionException(ex);
				}
				LOG.info("{} {} is kept sealed now; its jar leaves the mods folder when the game exits", a.id(), a.version());
			}).exceptionally(err -> {
				moving.remove(a.id());
				LOG.info("Couldn't move {} out of the mods folder now: {}", a.id(), UpdateManager.reasonOf(err));
				return null;
			});
		}
	}
}
