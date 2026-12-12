package dev.myriadclient.api.job;

import dev.myriadclient.api.Myriad;
import dev.myriadclient.api.event.Priority;
import dev.myriadclient.api.event.Subscribe;
import dev.myriadclient.api.event.events.TickEvent;
import dev.myriadclient.api.module.Module;
import org.jetbrains.annotations.ApiStatus;
import org.jspecify.annotations.Nullable;

/**
 * A module's main job. Starts on the first in-game tick while enabled, before jobs run. Leaving the world
 * ends the run and the next world starts a fresh one. Completion, failure or a user cancellation turns the
 * module off. For independent or concurrent work use {@link Jobs#start}.
 */
@ApiStatus.AvailableSince("2.20.0")
public final class ModuleJob<T> {
	private final Module owner;
	private final Step<T> step;
	private final Runnable stopped;
	private @Nullable Job<T> current;

	/**
	 * Bind once in a field or constructor. The step opens afresh for each run. {@code stopped} runs once when
	 * each job ends, including cancellation. Handle pauses separately in {@link Step.Run#pause}.
	 */
	public ModuleJob(Module owner, Step<T> step, Runnable stopped) {
		this.owner = owner;
		this.step = step;
		this.stopped = stopped;
		owner.whileEnabled(() -> Myriad.events().subscribe(this), () -> Myriad.events().unsubscribe(this));
	}

	/** The current root, or null before the first tick and between worlds. */
	public @Nullable Job<T> current() {
		return current;
	}

	@Subscribe(inGame = true, priority = Priority.BEFORE_ACTIONS)
	private void tick(TickEvent.Pre event) {
		if (current != null || !owner.isEnabled()) return;
		Job<T> started = Myriad.jobs().start(owner, step);
		current = started;
		started.result().whenComplete((value, failure) -> {
			if (current != started) return;
			current = null;
			try {
				stopped.run();
			} catch (RuntimeException ex) {
				owner.error("Could not stop " + started.name() + ": " + ex);
			} finally {
				if (owner.isEnabled() && (failure == null || !Why.of(failure).is(Why.LEFT_WORLD))) owner.disable();
			}
		});
	}
}
