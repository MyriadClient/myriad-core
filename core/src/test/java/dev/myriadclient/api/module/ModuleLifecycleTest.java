package dev.myriadclient.api.module;

import dev.myriadclient.api.Myriad;
import dev.myriadclient.api.event.Subscribe;
import dev.myriadclient.api.event.events.ModuleToggleEvent;
import dev.myriadclient.api.event.events.WorldEvent;
import dev.myriadclient.api.job.ModuleJob;
import dev.myriadclient.api.job.Step;
import dev.myriadclient.api.setting.BoolSetting;
import dev.myriadclient.api.setting.Setting;
import dev.myriadclient.testkit.MyriadTest;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ModuleLifecycleTest {
	static class Demo extends Module {
		final BoolSetting option = sgGeneral.bool("New name").id("old_name").build();

		Demo(String name) {
			super(Tags.WORLD, name, "");
		}
	}

	@Test
	void failedActivationReleasesEverything() {
		try (var client = MyriadTest.create()) {
			Demo target = client.register(new Demo("Target"));
			target.enable();
			Demo failed = client.register(new Demo("Failed") {
				@Override
				protected void onEnable() {
					Modules.suspend(this, target);
					target.option.override(this, Setting.Layer.MODULE, name(), true);
					Myriad.jobs().later(this, 5, () -> fail("leaked job"));
					throw new IllegalStateException("expected");
				}
			});
			failed.enable();
			client.assertReleased(failed);
			assertTrue(target.isEnabled());
			assertFalse(target.option.get());
		}
	}

	@Test
	void vetoAndMalformedHandlersNeverPublishPhantomToggles() {
		try (var client = MyriadTest.create()) {
			List<ModuleToggleEvent> toggles = new ArrayList<>();
			Myriad.events().listen(ModuleToggleEvent.class, toggles::add);
			Demo veto = client.register(new Demo("Veto") {
				@Override
				protected void onEnable() {
					disable();
				}
			});
			Demo invalid = client.register(new Demo("Invalid") {
				@Subscribe void broken() {}
			});
			veto.enable();
			invalid.enable();
			client.assertReleased(veto);
			client.assertReleased(invalid);
			assertTrue(toggles.isEmpty());
		}
	}

	@Test
	void unwindsOnlyStartedBindingsInReverseOrder() {
		try (var client = MyriadTest.create()) {
			List<Integer> stops = new ArrayList<>();
			Demo demo = client.register(new Demo("Demo"));
			demo.whileEnabled(() -> {}, () -> stops.add(1));
			demo.whileEnabled(() -> { throw new IllegalStateException(); }, () -> stops.add(2));
			demo.whileEnabled(() -> {}, () -> stops.add(3));
			demo.enable();
			client.assertReleased(demo);
			assertEquals(List.of(2, 1), stops);
		}
	}

	@Test
	void conditionalListenerFollowsOverrideAndActivation() {
		try (var client = MyriadTest.create()) {
			var listener = new Object();
			Demo demo = client.register(new Demo("Demo"));
			demo.listenWhile(listener, demo.option::get, demo.option);
			demo.enable();
			assertFalse(Myriad.events().isSubscribed(listener));
			demo.option.set(true);
			assertTrue(Myriad.events().isSubscribed(listener));
			demo.disable();
			assertFalse(Myriad.events().isSubscribed(listener));
			demo.enable();
			demo.option.set(false);
			assertFalse(Myriad.events().isSubscribed(listener));
		}
	}

	@Test
	void jobRestartsOnWorldChangeAndUserCancellationTurnsModuleOff() {
		try (var client = MyriadTest.create()) {
			Demo demo = client.register(new Demo("Worker"));
			List<String> stops = new ArrayList<>();
			var work = new ModuleJob<>(demo, Step.delay(10), () -> stops.add("stop"));
			demo.enable();
			client.tick();
			var first = work.current();
			assertNotNull(first);
			Myriad.events().post(WorldEvent.Leave.INSTANCE);
			assertTrue(demo.isEnabled());
			assertNull(work.current());
			client.tick();
			assertNull(work.current(), "a tick while disconnected must not restart the job");
			Myriad.events().post(WorldEvent.Join.INSTANCE);
			client.tick();
			assertNotNull(work.current());
			assertNotSame(first, work.current());
			work.current().cancel();
			client.assertReleased(demo);
			assertEquals(2, stops.size());
		}
	}
}
