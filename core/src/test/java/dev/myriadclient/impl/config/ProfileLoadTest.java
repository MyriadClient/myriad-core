package dev.myriadclient.impl.config;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.myriadclient.api.event.Subscription;
import dev.myriadclient.api.module.Module;
import dev.myriadclient.api.module.Tags;
import dev.myriadclient.api.setting.SavedSettings;
import dev.myriadclient.api.setting.Settings;
import dev.myriadclient.testkit.MyriadTest;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ProfileLoadTest {
	@Test
	void rejectsGroupCollisionsAndPreservesExistingKeys() {
		Settings settings = new Settings();
		var group = settings.group("Auto Walk");
		assertSame(group, settings.group("Auto Walk"));
		assertThrows(IllegalArgumentException.class, () -> settings.group("Auto-Walk"));
		var setting = group.bool("New Name").id("old_name").build();
		assertThrows(IllegalArgumentException.class, () -> group.bool("Old Name").build());
		setting.set(true);
		assertEquals(JsonParser.parseString("{\"auto_walk\":{\"old_name\":true}}"), settings.toJson());
	}

	@Test
	void migrationCanEnableAnotherModuleRegardlessOfOrder() {
		for (boolean reverse : new boolean[]{false, true}) {
			try (var client = MyriadTest.create()) {
				var other = client.register(new Module(Tags.WORLD, "Other", "") {});
				var changed = other.settings.group("General").bool("Changed").build();
				var target = client.register(new Module("original", Tags.WORLD, "Renamed", "") {
					boolean sawSetting;
					@Override protected void onEnable() { sawSetting = changed.get(); }
				});
				assertEquals("test:original", target.id().toString());
				var source = client.register(new Module(Tags.WORLD, "Source", "") {
					@Override public int settingsVersion() { return 2; }
					@Override protected void migrateSettings(int fromVersion, SavedSettings saved) {
						target.setEnabledSilently(true);
					}
				});
				var entries = new LinkedHashMap<Module, JsonObject>();
				entries.put(source, JsonParser.parseString("{\"settings\":{}}").getAsJsonObject());
				entries.put(target, new JsonObject());
				entries.put(other, JsonParser.parseString("{\"settings\":{\"general\":{\"changed\":true}}}").getAsJsonObject());
				ConfigManagerImpl.restoreModules(reverse ? entries.reversed() : entries);
				assertTrue(target.isEnabled());
				assertTrue(target.sawSetting);
			}
		}
	}

	@Test
	void stableGroupAndRemovableWatchesSurviveDispatch() {
		var settings = new Settings();
		var setting = settings.group("old_key", "New label").bool("Visible").build();
		var calls = new ArrayList<String>();
		var handle = new AtomicReference<Subscription>();
		handle.set(setting.watch(value -> {
			calls.add("first");
			handle.get().unsubscribe();
			setting.watch(next -> calls.add("later"));
		}));
		var groupWatch = settings.watch(changed -> calls.add("group"));
		setting.set(true);
		assertTrue(settings.toJson().has("old_key"));
		groupWatch.unsubscribe();
		groupWatch.unsubscribe();
		setting.set(false);
		assertEquals(3, calls.size());
		assertTrue(calls.contains("group"));
		assertEquals("later", calls.getLast());
	}

	@Test
	void failedMigrationKeepsOriginalDataAndRollsBackSiblingToggle() {
		try (var client = MyriadTest.create()) {
			var sibling = client.register(new Module(Tags.WORLD, "Sibling", "") {});
			var source = client.register(new Module(Tags.WORLD, "Broken", "") {
				boolean broken = true;
				@Override public int settingsVersion() { return 2; }
				@Override protected void migrateSettings(int fromVersion, SavedSettings saved) {
					saved.rename("general", "old", "updated");
					sibling.setEnabledSilently(true);
					if (broken) throw new IllegalArgumentException("expected");
				}
			});
			var setting = source.settings.group("General").bool("Updated").build();
			var original = JsonParser.parseString("""
				{"version":1,"enabled":true,"settings":{"general":{"old":true}},"unknown":42}
				""").getAsJsonObject();
			var raw = new JsonObject();
			raw.add(source.id().toString(), original.deepCopy());
			var entries = new LinkedHashMap<Module, JsonObject>();
			entries.put(source, raw.getAsJsonObject(source.id().toString()));
			entries.put(sibling, new JsonObject());
			var failed = ConfigManagerImpl.restoreModules(entries);
			assertTrue(failed.contains(source));
			assertFalse(source.isEnabled());
			assertFalse(sibling.isEnabled());
			var written = ConfigManagerImpl.saveModules(raw, entries.keySet(), failed);
			assertEquals(original, written.get(source.id().toString()));
			source.broken = false;
			assertTrue(ConfigManagerImpl.restoreModules(entries).isEmpty());
			assertTrue(setting.get());
			assertTrue(sibling.isEnabled());
			assertTrue(source.isEnabled());
		}
	}
}
