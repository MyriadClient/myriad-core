package dev.myriadclient.testkit;

import com.google.gson.JsonObject;
import dev.myriadclient.FakeApi;
import dev.myriadclient.api.Myriad;
import dev.myriadclient.api.event.events.InputEvent;
import dev.myriadclient.api.event.events.TickEvent;
import dev.myriadclient.api.event.events.WorldEvent;
import dev.myriadclient.api.module.Module;
import dev.myriadclient.impl.event.MyriadEventBus;

/**
 * One isolated addon unit test. Real event dispatch, module registration and jobs, no client or world.
 * Gameplay services are stubs. Use Myriad Testing for tests that need a player, UI or a server.
 */
public final class MyriadTest implements AutoCloseable {
	private final FakeApi api;
	private boolean closed;
	private Throwable failure;

	private MyriadTest() {
		api = FakeApi.install();
		((MyriadEventBus) Myriad.events()).setFailureHook((where, error) -> {
			if (failure == null) failure = new AssertionError(where, error);
		});
	}

	/** Installs the test API until closed. Run one test per JVM at a time. */
	public static synchronized MyriadTest create() {
		if (Myriad.isReady()) throw new IllegalStateException("Myriad is already running");
		return new MyriadTest();
	}

	/** Registers a module under the test namespace and returns it. */
	public <M extends Module> M register(M module) {
		api.modules().register(module, "test");
		return module;
	}

	/** Posts a fresh input event with no keys pressed. */
	public InputEvent input() {
		return Myriad.events().post(new InputEvent(false, false, false, false, false, false, false));
	}

	/** Drives tick handlers and jobs, including handlers marked inGame. */
	public void tick() {
		Myriad.events().post(TickEvent.Pre.INSTANCE);
		Myriad.events().post(TickEvent.Post.INSTANCE);
	}

	/** Simulates disconnecting. In-game handlers stay suspended until join. */
	public void leave() {
		Myriad.events().post(WorldEvent.Leave.INSTANCE);
	}

	/** Simulates joining. Call tick to start world bindings and jobs. */
	public void join() {
		Myriad.events().post(WorldEvent.Join.INSTANCE);
	}

	/** Runs profile migrations against a private copy of the settings object. */
	public JsonObject migrate(Module module, int fromVersion, JsonObject settings) {
		JsonObject copy = settings.deepCopy();
		module.upgradeSavedSettings(copy, fromVersion);
		return copy;
	}

	/** Checks the resources simulated by this fixture. */
	public void assertReleased(Module module) {
		if (module.isEnabled() || Myriad.events().isSubscribed(module) || Myriad.jobs().isBusy(module))
			throw new AssertionError(module + " is still active, subscribed or running jobs");
	}

	@Override
	public void close() {
		if (closed) return;
		closed = true;
		try {
			for (Module module : Myriad.modules()) module.setEnabledSilently(false);
			Myriad.events().post(WorldEvent.Leave.INSTANCE);
			if (failure != null) throw new AssertionError("Addon event handler failed", failure);
		} finally {
			FakeApi.uninstall();
		}
	}
}
