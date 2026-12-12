package dev.myriadclient.impl.ui;

import dev.myriadclient.impl.addon.StartupScope;
import dev.myriadclient.api.setting.Setting;
import dev.myriadclient.api.ui.SettingWidgets;
import dev.myriadclient.api.ui.widget.SettingRow;
import dev.myriadclient.api.ui.widget.Widget;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * Which widget edits each kind of setting in the settings windows: a factory per setting class, found by walking up
 * the setting's class (so an addon's subclass of a core setting gets core's editor unless it registers its own).
 */
final class SettingWidgetsImpl implements SettingWidgets {
	private static final class Entry {
		final Function<Setting<?>, Widget> factory;
		final boolean stacked;
		Entry previous;

		Entry(Function<Setting<?>, Widget> factory, boolean stacked, Entry previous) {
			this.factory = factory;
			this.stacked = stacked;
			this.previous = previous;
		}
	}

	private final Map<Class<?>, Entry> factories = new HashMap<>();

	@Override
	@SuppressWarnings("unchecked")
	public <S extends Setting<?>> void register(Class<S> type, Function<S, Widget> factory, boolean stacked) {
		StartupScope scope = StartupScope.current();
		Entry entry = new Entry(s -> factory.apply((S) s), stacked, scope == null ? null : factories.get(type));
		factories.put(type, entry);
		if (scope != null) scope.add(() -> remove(type, entry));
	}

	// A later addon may have replaced this editor before the earlier addon failed in postInitialize.
	private void remove(Class<?> type, Entry entry) {
		Entry current = factories.get(type);
		if (current == entry) {
			if (entry.previous == null) factories.remove(type);
			else factories.put(type, entry.previous);
			return;
		}
		while (current != null && current.previous != entry) current = current.previous;
		if (current != null) current.previous = entry.previous;
	}

	@Override
	public Widget create(Setting<?> setting) {
		for (Class<?> c = setting.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
			Entry e = factories.get(c);
			if (e != null) return new SettingRow(setting, e.factory.apply(setting), e.stacked);
		}
		return null;
	}
}
