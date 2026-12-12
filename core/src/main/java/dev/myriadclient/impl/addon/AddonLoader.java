package dev.myriadclient.impl.addon;

import dev.myriadclient.api.addon.Addon;
import dev.myriadclient.api.addon.AddonContext;
import dev.myriadclient.api.addon.AddonState;
import dev.myriadclient.api.addon.MyriadAddon;
import dev.myriadclient.api.module.Module;
import dev.myriadclient.impl.MyriadImpl;
import dev.myriadclient.impl.registry.RegistryImpl;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.entrypoint.EntrypointContainer;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * Finds every {@code "myriad"} entrypoint and drives addons through their phases. Core always goes first so its
 * categories, layouts and widgets exist before other addons initialise. A throwing addon is marked failed and its
 * registrations are removed; the rest keep loading.
 */
public final class AddonLoader {
	private static final Logger LOG = LoggerFactory.getLogger("Myriad/Addons");

	private final MyriadImpl myriad;
	private final List<Addon> addons = new ArrayList<>();
	private final Map<Addon, AddonContextImpl> contexts = new HashMap<>();
	/** Package prefix -> addon id, to attribute event handler exceptions. */
	private final Map<String, String> packages = new LinkedHashMap<>();
	/** Per-addon totals, including failed phases. */
	private final Map<String, Startup> startup = new HashMap<>();

	public AddonLoader(MyriadImpl myriad) {
		this.myriad = myriad;
	}

	public List<Addon> addons() {
		return Collections.unmodifiableList(addons);
	}

	public void discover() {
		List<EntrypointContainer<MyriadAddon>> found = new ArrayList<>();
		try {
			found.addAll(FabricLoader.getInstance().getEntrypointContainers("myriad", MyriadAddon.class));
		} catch (Throwable t) {
			LOG.error("Failed to instantiate Myriad addon entrypoints", t);
		}
		found.sort(Comparator.comparing((EntrypointContainer<MyriadAddon> c) -> !c.getProvider().getMetadata().getId().equals("myriad"))
			.thenComparing(c -> c.getProvider().getMetadata().getId()));
		for (EntrypointContainer<MyriadAddon> c : found) {
			Addon addon = new Addon(c.getProvider(), c.getEntrypoint());
			addons.add(addon);
			contexts.put(addon, new AddonContextImpl(addon, myriad));
			String pkg = c.getEntrypoint().getClass().getPackageName();
			packages.put(pkg.isEmpty() ? addon.id() : pkg + ".", addon.id());
			LOG.info("Found addon {} ({})", addon, addon.id());
		}
	}

	/**
	 * How long an addon took to start, for the Addons window: {@code initialize} (with registering its tags, just before)
	 * and {@code postInitialize}, up to the phase it failed in if it did. Null for an addon that never ran.
	 */
	public @Nullable Startup startup(String id) {
		return startup.get(id);
	}

	/** An addon's startup time in nanoseconds. */
	public record Startup(long initializeNanos, long postInitializeNanos) {
		public long totalNanos() {
			return initializeNanos + postInitializeNanos;
		}

		/**
		 * "Started in 38 ms (initialize 36 ms, postInitialize 2.1 ms)": what the addon added to the game's start, so a slow
		 * one can be found. A failed addon's time is up to the failure.
		 */
		public String describe(boolean failed) {
			String split = " (initialize " + ms(initializeNanos) + (failed ? "" : ", postInitialize " + ms(postInitializeNanos)) + ")";
			return (failed ? "Ran " + ms(totalNanos()) + " before failing" : "Started in " + ms(totalNanos())) + split;
		}

		private static String ms(long nanos) {
			double ms = nanos / 1e6;
			return (ms < 10 ? String.format(Locale.ROOT, "%.1f", ms) : String.valueOf(Math.round(ms))) + " ms";
		}
	}

	/** Best-effort owner of a class: the addon whose entrypoint package is the longest prefix of its name. */
	public String ownerOf(Class<?> klass) {
		String addon = addonOf(klass.getName());
		return addon != null ? addon : klass.getName();
	}

	/** The addon whose entrypoint package is the longest prefix of {@code className}, or null if none's is. */
	public @Nullable String addonOf(String className) {
		String best = null;
		int bestLen = -1;
		for (Map.Entry<String, String> e : packages.entrySet()) {
			if (className.startsWith(e.getKey()) && e.getKey().length() > bestLen) {
				best = e.getValue();
				bestLen = e.getKey().length();
			}
		}
		return best;
	}

	public void registerTags() {
		runPhase("registerTags", MyriadAddon::registerTags);
	}

	public void initialize() {
		runPhase("initialize", MyriadAddon::initialize);
	}

	public void postInitialize() {
		runPhase("postInitialize", MyriadAddon::postInitialize);
		for (Addon a : addons) {
			contexts.get(a).scope.commit();
			a.markLoaded();
		}
	}

	/** Runs a phase for each addon still loading. */
	private void runPhase(String phase, BiConsumer<MyriadAddon, AddonContext> action) {
		for (Addon addon : addons) {
			if (addon.state() == AddonState.FAILED) continue;
			long start = System.nanoTime();
			try {
				AddonContextImpl context = contexts.get(addon);
				context.scope.run(() -> action.accept(addon.entrypoint(), context));
			} catch (Throwable t) {
				LOG.error("Addon {} failed during {}; disabling it", addon.id(), phase, t);
				addon.markFailed(t);
			} finally {
				long took = System.nanoTime() - start;
				Startup elapsed = phase.equals("postInitialize") ? new Startup(0, took) : new Startup(took, 0);
				startup.merge(addon.id(), elapsed, (a, b) -> new Startup(a.initializeNanos + b.initializeNanos, a.postInitializeNanos + b.postInitializeNanos));
				long ms = took / 1_000_000;
				if (ms > 250) LOG.warn("Addon {} took {} ms in {}", addon.id(), ms, phase);
			}
			if (addon.state() == AddonState.FAILED) rollback(addon);
		}
	}

	private void rollback(Addon addon) {
		String id = addon.id();
		for (Module m : myriad.modules().ownedBy(id)) {
			m.setEnabled(false);
		}
		contexts.get(addon).scope.rollback();
		for (RegistryImpl<?> r : myriad.registries()) r.unregisterAll(id);
	}
}
