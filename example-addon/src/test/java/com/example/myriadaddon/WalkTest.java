package com.example.myriadaddon;

import dev.myriadclient.api.event.Subscribe;
import dev.myriadclient.api.event.events.InputEvent;
import dev.myriadclient.api.module.Module;
import dev.myriadclient.api.module.Tags;
import dev.myriadclient.testkit.MyriadTest;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WalkTest {
	static final class Walk extends Module {
		Walk() {
			super(Tags.MOVEMENT, "Walk", "Walks forward.");
		}

		@Subscribe
		private void walk(InputEvent event) {
			event.forward = true;
		}
	}

	@Test
	void walksOnlyWhileEnabled() {
		try (var client = MyriadTest.create()) {
			Walk walk = client.register(new Walk());
			assertFalse(client.input().forward);
			walk.enable();
			assertTrue(client.input().forward);
			walk.disable();
			client.assertReleased(walk);
			assertFalse(client.input().forward);
		}
	}
}
