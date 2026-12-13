package dev.myriadclient.impl.share;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.myriadclient.api.module.Module;
import dev.myriadclient.api.module.Tags;
import dev.myriadclient.api.setting.BoolSetting;
import dev.myriadclient.api.setting.SavedSettings;
import dev.myriadclient.api.setting.IntSetting;
import dev.myriadclient.api.setting.SettingGroup;
import dev.myriadclient.api.setting.Settings;
import dev.myriadclient.api.setting.StringSetting;
import dev.myriadclient.testkit.MyriadTest;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShareableSettingsTest {
	private final Settings settings = new Settings();
	private final SettingGroup general = settings.group("General");
	private final IntSetting range = general.integer("Range").defaultValue(4).range(1, 10).build();
	private final IntSetting delay = general.integer("Delay").defaultValue(2).range(0, 10).build();
	private final StringSetting webhook = general.string("Webhook").protect().build();
	private final SettingGroup module = settings.group("Module");
	private final BoolSetting hold = module.bool("Hold").build();

	@Test
	void sharesChangedValuesButNeverProtectedOnes() {
		range.set(7);
		webhook.set("https://discord.example/secret");
		hold.set(true);
		JsonObject shared = ShareManager.shareable(settings, false);
		assertEquals(7, shared.getAsJsonObject("general").get("range").getAsInt());
		assertFalse(shared.getAsJsonObject("general").has("delay"), "defaults stay out");
		assertFalse(shared.toString().contains("secret"), "protected values never go in");
		assertFalse(shared.has("module"), "binds only when asked");
		assertTrue(ShareManager.shareable(settings, true).getAsJsonObject("module").get("hold").getAsBoolean());
	}

	@Test
	void sharedValuesKeepStableKeysAcrossDisplayRenames() {
		var renamed = general.integer("Search Range").id("legacy").build();
		renamed.set(7);
		JsonObject group = ShareManager.shareable(settings, false).getAsJsonObject("general");
		assertEquals(7, group.get("legacy").getAsInt());
		assertFalse(group.has("search_range"));
	}

	@Test
	void protectedIsMarkedOnTheSetting() {
		assertTrue(webhook.isProtected());
		assertFalse(range.isProtected());
		JsonObject row = ShareView.setting(webhook);
		assertTrue(row.get("protected").getAsBoolean());
		assertFalse(row.has("value") || row.has("shown"));
	}

	@Test
	void aTrialTurnsOnWhatWasOnForTheSharer() {
		JsonArray whole = JsonParser.parseString("""
			[{"id": "a:kill_aura", "enabled": true}, {"id": "a:scaffold", "enabled": false}, {"id": "a:freecam", "enabled": false},
			 {"id": "b:not_installed", "enabled": true}]""").getAsJsonArray();
		assertEquals(Set.of("a:kill_aura"), ShareManager.trialMembers(whole, id -> id.startsWith("a:")));
		JsonArray settingsOnly = JsonParser.parseString("""
			[{"id": "a:kill_aura", "enabled": false}, {"id": "a:scaffold"}]""").getAsJsonArray();
		assertEquals(Set.of("a:kill_aura", "a:scaffold"), ShareManager.trialMembers(settingsOnly, id -> true), "none on: all of them");
	}

	@Test
	void sharesUseOnlyDataMigrationsAndLeaveTheOriginalIntact() {
		try (var client = MyriadTest.create()) {
			var demo = client.register(new Module(Tags.WORLD, "Demo", "") {
				boolean profile;
				@Override public int settingsVersion() { return 3; }
				@Override protected void migrateSettings(int version, SavedSettings saved) {
					profile = true;
					super.migrateSettings(version, saved);
				}
				@Override protected void migrateValues(int version, SavedSettings saved) {
					if (version == 1) saved.renameGroup("legacy", "general");
					if (version == 2) saved.rename("general", "old", "value");
				}
			});
			var entry = JsonParser.parseString("""
				{"settings":{"legacy":{"old":7}}}
				""").getAsJsonObject();
			assertTrue(ShareManager.sharedValues(demo, entry).has("legacy"));
			entry.addProperty("settingsVersion", 1);
			var upgraded = ShareManager.sharedValues(demo, entry);
			assertEquals(7, upgraded.getAsJsonObject("general").get("value").getAsInt());
			assertFalse(demo.profile);
			assertTrue(entry.getAsJsonObject("settings").has("legacy"));
			assertEquals(upgraded, client.migrate(demo, 1, entry.getAsJsonObject("settings")));
			assertTrue(demo.profile);
			entry.addProperty("settingsVersion", 4);
			assertThrows(IllegalArgumentException.class, () -> ShareManager.sharedValues(demo, entry));
			entry.addProperty("settingsVersion", "1");
			assertThrows(IllegalArgumentException.class, () -> ShareManager.sharedValues(demo, entry));
		}
	}
}
