package dev.myriadclient.impl.config;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.myriadclient.api.module.Module;
import dev.myriadclient.api.module.Tags;
import dev.myriadclient.api.setting.SavedSettings;
import dev.myriadclient.api.setting.Settings;
import dev.myriadclient.testkit.MyriadTest;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;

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
}
