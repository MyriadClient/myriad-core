package dev.myriadclient.api.setting;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.myriadclient.api.event.Subscription;
import dev.myriadclient.api.registry.MyriadId;
import org.jetbrains.annotations.ApiStatus;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * The settings of one module or panel, organised in groups. Setting ids are unique within their group; the JSON
 * form nests by group ({@code {"general": {"range": 4.5}, "targets": {...}}}). Commands accept a bare setting id
 * when it is unambiguous, or {@code group.setting}. A module has its own in {@code Module.settings}; an addon's are in
 * its {@link dev.myriadclient.api.addon.AddonSettings}.
 */
public class Settings {
	private final List<SettingGroup> groups = new ArrayList<>();
	private final List<SettingGroup> view = Collections.unmodifiableList(groups);
	private @Nullable ChangeListeners<Setting<?>> listeners;

	/**
	 * Returns the group with this name, creating it if needed (exact name, case and all). A new group is added after the
	 * others; the first one starts open in the settings window, later ones folded.
	 *
	 * @throws IllegalArgumentException if the normalized id is empty or another label already uses it
	 */
	public SettingGroup group(String name) {
		for (SettingGroup g : groups) if (g.name().equals(name)) return g;
		return group(MyriadId.toPath(name), name);
	}

	/** Creates a group with an explicit, stable snake_case key, or returns the matching group. */
	@ApiStatus.AvailableSince("2.20.0")
	public SettingGroup group(String id, String name) {
		if (id.isEmpty() || !id.equals(MyriadId.toPath(id))) throw new IllegalArgumentException("Invalid setting group id '" + id + "'");
		for (SettingGroup other : groups) {
			if (other.id().equals(id) && other.name().equals(name)) return other;
			if (other.id().equals(id) || other.name().equals(name))
				throw new IllegalArgumentException("Group '" + name + "' (" + id + ") conflicts with '" + other.name() + "' (" + other.id() + ")");
		}
		SettingGroup g = new SettingGroup(this, id, name);
		// The first group (a module's "General") starts open; the rest are sub-menus and start folded.
		g.setExpanded(groups.isEmpty());
		groups.add(g);
		return g;
	}

	/**
	 * Runs {@code listener} after any of these settings changes, including ones added later. Use it to drop work
	 * cached from the settings, e.g. {@code settings.onAnyChanged(s -> storage.invalidateAll())}.
	 */
	public void onAnyChanged(Consumer<Setting<?>> listener) {
		listeners().add(listener);
	}

	/** Like {@link #onAnyChanged} with a handle to stop listening. Subscribe and unsubscribe on the render thread. */
	@ApiStatus.AvailableSince("2.20.0")
	public Subscription watch(Consumer<Setting<?>> listener) {
		return listeners().watch(listener);
	}

	private ChangeListeners<Setting<?>> listeners() {
		if (listeners == null) listeners = new ChangeListeners<>();
		return listeners;
	}

	void changed(Setting<?> setting) {
		if (listeners != null) listeners.fire(setting);
	}

	/** The groups in the order they were made; unmodifiable, and follows later additions. */
	public List<SettingGroup> groups() {
		return view;
	}

	/** Every setting of every group, in order; a copy. */
	public List<Setting<?>> all() {
		List<Setting<?>> list = new ArrayList<>();
		for (SettingGroup g : groups) list.addAll(g.settings());
		return list;
	}

	/**
	 * Looks up {@code group.setting}, or a bare setting id (first match), by id and ignoring case; empty if none
	 * matches.
	 */
	public Optional<Setting<?>> get(String key) {
		int dot = key.indexOf('.');
		if (dot > 0) {
			String group = key.substring(0, dot), id = key.substring(dot + 1);
			for (SettingGroup g : groups) {
				if (!g.id().equalsIgnoreCase(group)) continue;
				for (Setting<?> s : g.settings()) if (s.id().equalsIgnoreCase(id)) return Optional.of(s);
			}
			return Optional.empty();
		}
		for (SettingGroup g : groups) for (Setting<?> s : g.settings()) if (s.id().equalsIgnoreCase(key)) return Optional.of(s);
		return Optional.empty();
	}

	/** The shortest key that identifies {@code setting}: its id, or {@code group.id} if another group reuses the id. */
	public String keyOf(Setting<?> setting) {
		SettingGroup group = setting.group();
		if (group != null) {
			for (SettingGroup other : groups) {
				if (other == group) continue;
				for (Setting<?> s : other.settings()) if (s.id().equals(setting.id())) return group.id() + "." + setting.id();
			}
		}
		return setting.id();
	}

	void checkUnique(SettingGroup group, Setting<?> setting) {
		for (Setting<?> s : group.settings()) {
			if (s.id().equals(setting.id())) throw new IllegalArgumentException("Duplicate setting id '" + setting.id() + "' in group '" + group.name() + "'");
		}
	}

	/** Takes every override {@code owner} laid on these settings off. */
	public void releaseAll(Object owner) {
		for (Setting<?> s : all()) s.release(owner);
	}

	/** Sets every setting back to its default (overrides stay laid on top). */
	public void resetAll() {
		for (Setting<?> s : all()) s.reset();
	}

	/**
	 * Only values that differ from their defaults are written, so improving a default in an update reaches users who
	 * never changed it. Buttons aren't written; groups with nothing to write are left out.
	 */
	public JsonObject toJson() {
		JsonObject o = new JsonObject();
		for (SettingGroup g : groups) {
			JsonObject go = new JsonObject();
			for (Setting<?> s : g.settings()) if (s.isSerializable() && !s.isDefault()) go.add(s.id(), s.toJson());
			if (!go.isEmpty()) o.add(g.id(), go);
		}
		return o;
	}

	/**
	 * Like {@link #toJson()}, also keeping what {@code previous} (the JSON loaded before) holds that these settings
	 * don't know: values of settings a newer version added (after a downgrade), or of ones another version renamed. So
	 * going back and forth between versions loses nothing.
	 */
	public JsonObject toJson(@Nullable JsonObject previous) {
		JsonObject o = previous == null ? new JsonObject() : previous.deepCopy();
		for (SettingGroup g : groups) {
			JsonElement ge = o.get(g.id());
			if (ge == null || !ge.isJsonObject()) {
				o.remove(g.id());
				continue;
			}
			JsonObject go = ge.getAsJsonObject();
			for (Setting<?> s : g.settings()) if (s.isSerializable()) go.remove(s.id());
			if (go.isEmpty()) o.remove(g.id());
		}
		for (var e : toJson().entrySet()) {
			JsonElement kept = o.get(e.getKey());
			if (kept != null && kept.isJsonObject()) {
				for (var v : e.getValue().getAsJsonObject().entrySet()) kept.getAsJsonObject().add(v.getKey(), v.getValue());
			} else {
				o.add(e.getKey(), e.getValue());
			}
		}
		return o;
	}

	/**
	 * Loads known groups/ids. Settings missing from the JSON are reset to their defaults (only non-defaults are
	 * saved); unknown keys are ignored here, and {@link #toJson(JsonObject)} keeps them when saving. A value that can't be
	 * read leaves that setting as it was and doesn't stop the rest.
	 */
	public void fromJson(JsonObject o) {
		for (SettingGroup g : groups) {
			JsonElement ge = o.get(g.id());
			JsonObject go = ge != null && ge.isJsonObject() ? ge.getAsJsonObject() : new JsonObject();
			for (Setting<?> s : g.settings()) {
				if (!s.isSerializable()) continue;
				JsonElement e = go.get(s.id());
				if (e == null) {
					s.reset();
					continue;
				}
				try {
					s.fromJson(e);
				} catch (RuntimeException ignored) {
					// Keep the current value; a bad entry must not stop the rest from loading.
				}
			}
		}
	}
}
