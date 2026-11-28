package dev.myriadclient.impl.loader;

import dev.myriadclient.impl.MyriadApi;
import dev.myriadclient.impl.update.DevKey;
import dev.myriadclient.impl.update.RootKeys;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.metadata.LoaderModMetadata;
import net.fabricmc.loader.impl.util.log.Log;
import net.fabricmc.loader.impl.util.log.LogCategory;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Invite-only addons, loaded from memory when the game starts. Each is kept as a jar sealed for this player
 * ({@link PrivateStore}) and opens only with a lease in date, signed by Myriad's Library, and the Myriad session the
 * lease was issued to. An addon that can't be opened or loaded is left out, with a reason the Addons window shows;
 * the game and every other addon start as usual.
 *
 * <p>Every start that can reach Myriad's API asks for a new lease first, so an addon whose developer took the player's
 * access away stops loading at the next start. With no network: an addon loads for as long as its lease lasts (a week
 * from its last renewal), and only while the computer's clock agrees with the latest time Myriad saw for it. The
 * public docs say what this is and isn't.
 *
 * <p>Runs before the game's libraries are available: only the JDK and Fabric Loader are used here.
 */
public final class MemoryAddons {
	private static final LogCategory LOG = LogCategory.createCustom("Myriad", "Addons");
	/** How long starting the game may wait for the API, in all, when a lease needs renewing first. */
	private static final Duration RENEW_LIMIT = Duration.ofSeconds(4);
	/**
	 * How far behind the latest time seen the clock may read before it counts as set back: small corrections only.
	 */
	public static final long SEEN_SLACK = 3600;
	private static final Map<String, Loaded> LOADED = Collections.synchronizedMap(new LinkedHashMap<>());
	private static final Map<String, String> PROBLEMS = Collections.synchronizedMap(new LinkedHashMap<>());
	private static final Map<String, String> REMOVED = Collections.synchronizedMap(new LinkedHashMap<>());

	/** An addon loaded from memory this launch. */
	public record Loaded(String id, String version, String sha256, long leaseExpires) {
	}

	/** An addon that isn't loading, and why, in words for the player. */
	public static final class Refusal extends Exception {
		public Refusal(String why) {
			super(why, null, false, false);
		}
	}

	/** Gets a new lease from the API; fails when it can't be asked or says no. */
	public interface Renewer {
		Lease renew(String id, String version, String token) throws IOException;
	}

	private MemoryAddons() {
	}

	/** The addons loaded from memory this launch, by id. */
	public static Map<String, Loaded> loaded() {
		synchronized (LOADED) {
			return new LinkedHashMap<>(LOADED);
		}
	}

	/** The invite-only addons kept here that didn't load this launch, with why. */
	public static Map<String, String> problems() {
		synchronized (PROBLEMS) {
			return new LinkedHashMap<>(PROBLEMS);
		}
	}

	/** The addons the player removed last session, cleared out at this start: their names by id. */
	public static Map<String, String> removed() {
		synchronized (REMOVED) {
			return new LinkedHashMap<>(REMOVED);
		}
	}

	/** {@code id} didn't load this launch, but has a lease again now: said in place of why it didn't. */
	public static void restored(String id) {
		PROBLEMS.computeIfPresent(id, (k, why) -> "it can be opened again now; restart the game to load it");
	}

	/** Forgets why {@code id} didn't load (it was removed, or installed afresh). */
	public static void forget(String id) {
		PROBLEMS.remove(id);
	}

	/** Loads every invite-only addon kept in {@code gameDir}. Never throws: what fails is noted in {@link #problems()}. */
	static void start(FabricLoaderImpl loader) {
		Path gameDir = loader.getGameDir();
		Map<String, String> installed = PrivateStore.installed(gameDir);
		if (installed.isEmpty()) return;
		String loaderProblem = MemoryMods.loaderProblem(MemoryMods.installed(loader, "fabricloader"));
		if (loaderProblem != null) {
			installed.keySet().forEach(id -> refuse(id, loaderProblem));
			return;
		}
		String token = SessionFile.token(gameDir.resolve("myriad").resolve("account").resolve("session.json"), MyriadApi.API);
		long deadline = System.nanoTime() + RENEW_LIMIT.toNanos();
		boolean[] offline = {false};
		// One wait for all of them: when the API can't be reached for the first, the rest don't wait again.
		Renewer renewer = (id, version, t) -> {
			Duration left = Duration.ofNanos(deadline - System.nanoTime());
			if (offline[0] || left.toMillis() < 200) throw new IOException("no time left to ask");
			try {
				return LeaseClient.renew(MyriadApi.API, id, version, t, left);
			} catch (LeaseClient.Refused e) {
				throw e;
			} catch (IOException e) {
				offline[0] = true;
				throw e;
			}
		};
		for (Map.Entry<String, String> e : installed.entrySet()) {
			String id = e.getKey(), version = e.getValue();
			String removing = PrivateStore.removing(gameDir, id);
			if (removing != null) {
				try {
					PrivateStore.remove(gameDir, id);
					REMOVED.put(id, removing);
				} catch (IOException ex) {
					refuse(id, "it couldn't be removed; delete its folder in myriad/library/private yourself");
				}
				continue;
			}
			try {
				Opened opened = unseal(gameDir, id, version, token, System.currentTimeMillis() / 1000, RootKeys.trusted(), renewer);
				MemoryJar jar = MemoryJar.of(id, opened.jar());
				LoaderModMetadata meta = MemoryMods.metadata(jar, loader.isDevelopmentEnvironment());
				String problem = MemoryMods.problem(jar, meta, id, version, mod -> MemoryMods.installed(loader, mod), MemoryMods.runtimeNamespace());
				if (problem != null) throw new Refusal(problem);
				MemoryMods.register(loader, jar, meta);
				LOADED.put(id, new Loaded(id, version, opened.lease().sha256(), opened.lease().expires()));
				Log.info(LOG, "Loaded invite-only addon %s %s from memory", id, version);
			} catch (Refusal r) {
				refuse(id, r.getMessage());
			} catch (IOException ex) {
				refuse(id, ex.getMessage() == null ? "it couldn't be read" : ex.getMessage());
			} catch (Throwable t) {
				refuse(id, "it couldn't be loaded (" + t.getClass().getSimpleName() + ")");
			}
		}
	}

	private static void refuse(String id, String why) {
		PROBLEMS.put(id, why);
		Log.warn(LOG, "Invite-only addon %s isn't loaded: %s", id, why);
	}

	/** A jar opened in memory, and the lease that opened it. */
	public record Opened(byte[] jar, Lease lease) {
	}

	/**
	 * Opens the sealed jar kept for {@code id} {@code version}. A new lease is asked of {@code renewer} first (kept when
	 * it comes); the lease kept beside the jar is used only when that can't be had and the kept one is good at
	 * {@code now} (unix seconds) on a clock not set back. The API refusing access, or withdrawing the release, refuses
	 * even a lease still in date. Without a lease and the session it was issued to, nothing opens.
	 */
	public static Opened unseal(Path gameDir, String id, String version, @Nullable String token, long now, List<DevKey> roots, @Nullable Renewer renewer) throws Refusal {
		Lease lease = kept(gameDir, id, version);
		String note = PrivateStore.note(gameDir, id);
		// A refusal remembered from last time is asked about again (access may be back), and said again if it can't be.
		boolean remembered = lease == null && note != null;
		if (remembered && (token == null || renewer == null)) throw new Refusal(note);
		if (token == null) throw new Refusal("sign in with Minecraft again to use it (in the Addons window)");
		Lease.Check check = lease == null ? Lease.Check.EXPIRED : lease.check(now, roots);
		if (check == Lease.Check.CLOCK) throw new Refusal(CLOCK_BEFORE_LEASE);
		boolean behind = check == Lease.Check.GOOD && now < PrivateStore.seen(gameDir, id) - SEEN_SLACK;
		boolean usable = check == Lease.Check.GOOD && !behind;
		String why = remembered ? note
			: (lease == null ? "its lease is missing"
			: behind ? "this computer's clock is behind the last time it loaded; set the clock, or"
			: check == Lease.Check.EXPIRED ? "its lease ran out" : "its lease isn't one Myriad's Library made") + ": go online and restart the game";
		Lease fresh = ask(gameDir, id, version, token, now, roots, renewer, usable, why);
		boolean renewed = fresh != null;
		if (renewed) lease = fresh;
		byte[] key;
		try {
			key = lease.contentKey(token);
		} catch (GeneralSecurityException | RuntimeException e) {
			// A lease from another sign-in (the player signed in again since): this session needs its own.
			if (renewed) throw new Refusal("its lease doesn't open with your sign-in; sign in with Minecraft again");
			lease = ask(gameDir, id, version, token, now, roots, renewer, false, "its lease is from an earlier sign-in: go online and restart the game");
			try {
				key = lease.contentKey(token);
			} catch (GeneralSecurityException | RuntimeException e2) {
				throw new Refusal("its lease doesn't open with your sign-in; sign in with Minecraft again");
			}
		}
		Opened opened;
		try {
			opened = new Opened(Sealed.open(PrivateStore.sealed(gameDir, id, version), key, lease), lease);
		} catch (IOException e) {
			throw new Refusal("its file is damaged (" + e.getMessage() + "); remove it and install it again from the Addons window");
		} finally {
			Lease.forget(key);
		}
		try {
			// A clock once set far ahead by mistake is cleared by the next lease from the Library (it resets the mark).
			PrivateStore.saw(gameDir, id, now);
		} catch (IOException ignored) {
			// Loads all the same; the mark moves on next time.
		}
		return opened;
	}

	private static final String CLOCK_BEFORE_LEASE = "this computer's clock is set before its lease began; set the clock and restart the game";

	/**
	 * A new lease from the API, checked and kept. Null, when {@code usable} (the kept lease may be used), if the API
	 * can't be reached or gives no clear answer ({@code why}, the whole reason, otherwise); refused whatever {@code usable} says when the API says the player has
	 * no access (the kept lease is dropped) or the release is withdrawn.
	 */
	private static @Nullable Lease ask(Path gameDir, String id, String version, String token, long now, List<DevKey> roots, @Nullable Renewer renewer, boolean usable, String why) throws Refusal {
		Lease lease;
		try {
			if (renewer == null) throw new IOException("offline");
			lease = renewer.renew(id, version, token);
		} catch (LeaseClient.Refused e) {
			String said = refusal(e.status());
			if (e.status() == 403) {
				try {
					PrivateStore.dropLease(gameDir, id, version, said);
				} catch (IOException ignored) {
					// It's refused either way; the lease left behind runs out on its own.
				}
				throw new Refusal(said);
			}
			if (e.status() == 404) throw new Refusal(said);
			if (usable) return null; // 401 or 409: the kept lease still opens it; the Addons window takes it from there
			throw new Refusal(said);
		} catch (IOException e) {
			if (usable) return null;
			throw new Refusal(why);
		}
		Lease.Check check = lease.id().equals(id) && lease.version().equals(version) ? lease.check(now, roots) : Lease.Check.UNTRUSTED;
		if (check == Lease.Check.CLOCK) throw new Refusal(CLOCK_BEFORE_LEASE);
		if (check != Lease.Check.GOOD) {
			if (usable) return null;
			throw new Refusal("the lease Myriad's API sent doesn't check out; try again later");
		}
		try {
			PrivateStore.putLease(gameDir, id, version, lease.text());
		} catch (IOException e) {
			// Usable now all the same; it'll be asked for again next time.
		}
		return lease;
	}

	/** The lease kept for this version, if it reads as one for exactly this addon and version. */
	private static @Nullable Lease kept(Path gameDir, String id, String version) {
		String text = PrivateStore.lease(gameDir, id, version);
		if (text == null) return null;
		try {
			Lease l = Lease.parse(text);
			return l.id().equals(id) && l.version().equals(version) ? l : null;
		} catch (IOException e) {
			return null;
		}
	}

	/** What the API's refusal of a lease means, for the player. */
	public static String refusal(int status) {
		return switch (status) {
			case 401 -> "your Myriad sign-in has ended: sign in with Minecraft again (in the Addons window)";
			case 403 -> "your access to it was taken away; ask its developer for a new code";
			case 404 -> "this release isn't available any more; update it from the Addons window";
			default -> "it has to be downloaded again; remove it and install it again from the Addons window";
		};
	}
}
