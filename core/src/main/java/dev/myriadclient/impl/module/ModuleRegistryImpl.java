package dev.myriadclient.impl.module;

import dev.myriadclient.api.Myriad;
import dev.myriadclient.api.addon.Addon;
import dev.myriadclient.api.module.Module;
import dev.myriadclient.api.module.ModuleGroup;
import dev.myriadclient.api.module.ModuleRegistry;
import dev.myriadclient.api.module.Tag;
import dev.myriadclient.api.registry.MyriadId;
import dev.myriadclient.impl.registry.RegistryImpl;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** The module registry behind {@link ModuleRegistry}: modules are given their namespace and window as they're registered. */
public final class ModuleRegistryImpl extends RegistryImpl<Module> implements ModuleRegistry {
	/** Exact class to instance, read without locking so per-frame lookups stay cheap. */
	private final Map<Class<?>, Module> byClass = new ConcurrentHashMap<>();
	private final Map<MyriadId, Module> aliases = new HashMap<>();
	/** {@link #groups()} as worked out from these module and group snapshots; worked out again once either changes. */
	private volatile Groups groups;

	private record Groups(Collection<Module> modules, Collection<ModuleGroup> declared, List<ModuleGroup> list) {
	}

	public ModuleRegistryImpl() {
		super("module");
	}

	@Override
	public synchronized Module register(Module module, String owner) {
		module.assignNamespace(owner);
		if (module.group() == null) module.assignGroup(ModuleGroup.addonWindow(owner, addonName(owner)));
		super.register(module, owner);
		byClass.put(module.getClass(), module);
		for (MyriadId former : module.formerIds()) aliases.putIfAbsent(former, module);
		return module;
	}

	@Override
	public synchronized boolean unregister(MyriadId id) {
		Optional<Module> m = get(id);
		boolean removed = super.unregister(id);
		if (removed) {
			byClass.remove(m.get().getClass(), m.get());
			if (!m.get().formerIds().isEmpty()) {
				aliases.clear();
				for (Module module : values()) for (MyriadId former : module.formerIds()) aliases.putIfAbsent(former, module);
			}
		}
		return removed;
	}

	/** The module with {@code id}, or the one saved under it before a rename ({@link Module#formerIds()}). */
	@Override
	public synchronized Optional<Module> get(MyriadId id) {
		Optional<Module> m = super.get(id);
		return m.isPresent() ? m : Optional.ofNullable(aliases.get(id));
	}

	@Override
	public <C extends Module> Optional<C> get(Class<C> type) {
		return Optional.ofNullable(type.cast(byClass.get(type)));
	}

	@Override
	public <C extends Module> C getOrNull(Class<C> type) {
		return type.cast(byClass.get(type));
	}

	@Override
	public Optional<Module> byName(String name) {
		String n = normalize(name);
		for (Module m : values()) {
			if (normalize(m.name()).equals(n) || normalize(m.id().path()).equals(n) || m.id().toString().equalsIgnoreCase(name)) return Optional.of(m);
		}
		return Optional.empty();
	}

	@Override
	public List<Module> withTag(Tag tag) {
		List<Module> list = new ArrayList<>();
		for (Module m : values()) if (m.hasTag(tag)) list.add(m);
		return list;
	}

	@Override
	public List<Module> inGroup(ModuleGroup group) {
		List<Module> list = new ArrayList<>();
		for (Module m : values()) if (group.equals(m.group())) list.add(m);
		return list;
	}

	@Override
	public List<ModuleGroup> groups() {
		Collection<Module> modules = values();
		Collection<ModuleGroup> declared = Myriad.groups().values();
		Groups cached = groups;
		if (cached != null && cached.modules == modules && cached.declared == declared) return cached.list;
		Set<ModuleGroup> found = new LinkedHashSet<>();
		Map<String, Integer> addons = new HashMap<>();
		for (Module m : modules) {
			found.add(m.group());
			addons.putIfAbsent(m.group().addon(), addons.size());
		}
		List<ModuleGroup> order = List.copyOf(declared);
		List<ModuleGroup> out = new ArrayList<>(found);
		out.sort(Comparator.comparingInt((ModuleGroup g) -> addons.get(g.addon())).thenComparingInt(g -> {
			int i = order.indexOf(g);
			return i < 0 ? Integer.MAX_VALUE : i;
		}));
		List<ModuleGroup> list = List.copyOf(out);
		groups = new Groups(modules, declared, list);
		return list;
	}

	@Override
	public List<Module> enabled() {
		List<Module> list = new ArrayList<>();
		for (Module m : values()) if (m.isEnabled()) list.add(m);
		return list;
	}

	@Override
	public boolean isEnabled(Class<? extends Module> type) {
		return get(type).map(Module::isEnabled).orElse(false);
	}

	/** An addon's short name ("Essentials" for "Myriad Essentials"), for its own window. */
	private static String addonName(String owner) {
		for (Addon a : Myriad.addons()) {
			if (!a.id().equals(owner)) continue;
			String n = a.name();
			return n.startsWith("Myriad ") && n.length() > 7 ? n.substring(7) : n;
		}
		return owner;
	}

	private static String normalize(String s) {
		return s.replace(" ", "").replace("_", "").replace("-", "").toLowerCase();
	}
}
