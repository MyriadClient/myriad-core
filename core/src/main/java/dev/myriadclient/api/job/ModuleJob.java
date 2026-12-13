package dev.myriadclient.api.job;

import dev.myriadclient.api.Myriad;
import dev.myriadclient.api.event.Priority;
import dev.myriadclient.api.event.Subscribe;
import dev.myriadclient.api.event.events.TickEvent;
import dev.myriadclient.api.module.Module;
import dev.myriadclient.api.service.Containers;
import dev.myriadclient.api.service.Placement;
import dev.myriadclient.api.util.Async;
import dev.myriadclient.api.util.Threads;
import net.minecraft.core.BlockPos;
import org.jetbrains.annotations.ApiStatus;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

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

	/**
	 * A continuous job with optional lifecycle hooks, for example
	 * {@code ModuleJob.loop(this, "Trading", this::trade).onStop(this::close).build()}.
	 * For a finite operation or a result use the constructor with a {@link Step}.
	 */
	@ApiStatus.AvailableSince("2.20.0")
	public static Loop loop(Module owner, String name, Runnable tick) {
		return new Loop(owner, name, tick);
	}

	/** Configures one continuous job. Each hook replaces the previous one of its kind. */
	@ApiStatus.AvailableSince("2.20.0")
	public static final class Loop {
		private static final Runnable NOTHING = () -> {};
		private final Module owner;
		private final String name;
		private final Runnable tick;
		private Runnable start = NOTHING, pause = NOTHING, resume = NOTHING, stop = NOTHING;
		private Supplier<@Nullable String> status = () -> null;

		private Loop(Module owner, String name, Runnable tick) {
			this.owner = Objects.requireNonNull(owner);
			this.name = Objects.requireNonNull(name);
			this.tick = Objects.requireNonNull(tick);
		}

		/** Runs before the first tick of each world. */
		public Loop onStart(Runnable action) {
			start = Objects.requireNonNull(action);
			return this;
		}

		/** Releases transient work while paused. */
		public Loop onPause(Runnable action) {
			pause = Objects.requireNonNull(action);
			return this;
		}

		/** Runs when the player resumes the job. */
		public Loop onResume(Runnable action) {
			resume = Objects.requireNonNull(action);
			return this;
		}

		/** Runs once at the end of each job, including a disconnect or cancellation. */
		public Loop onStop(Runnable action) {
			stop = Objects.requireNonNull(action);
			return this;
		}

		/** A live description for the Jobs window. Null shows the original name. */
		public Loop status(Supplier<@Nullable String> description) {
			status = Objects.requireNonNull(description);
			return this;
		}

		/** Binds a snapshot of these hooks to the module. Call once during construction. */
		public ModuleJob<Void> build() {
			Runnable begin = start, suspend = pause, proceed = resume;
			Supplier<@Nullable String> detail = status;
			Step<Void> step = Step.of(name, () -> new Step.Run<Void>() {
				@Override public void start(JobContext ctx) { begin.run(); }
				@Override public void pause(JobContext ctx) { suspend.run(); }
				@Override public void resume(JobContext ctx) { proceed.run(); }
				@Override public @Nullable String status() { return detail.get(); }

				@Override
				public Progress<Void> tick(JobContext ctx) {
					tick.run();
					return Progress.running();
				}
			});
			return new ModuleJob<>(owner, step.named(() -> Objects.requireNonNullElse(detail.get(), name)), stop);
		}
	}

	/** Whether the current job can accept work, excluding pauses and teardown. */
	@ApiStatus.AvailableSince("2.20.0")
	public boolean active() {
		return current instanceof JobNode<?> node && node.state().isActive() && !node.isPaused() && owner.isEnabled();
	}

	/**
	 * Registers a completion on the render thread for this run only. Both successes and failures from
	 * before a pause, cancellation or world change are ignored. Call from the render thread.
	 */
	@ApiStatus.AvailableSince("2.20.0")
	public <V> void whenActive(CompletionStage<V> future, BiConsumer<V, Throwable> action) {
		Threads.assertRender();
		if (active()) watch(() -> future, action, null);
	}

	/**
	 * For a chain of async operations, wrap each request before attaching its next step. The returned
	 * future completes on the render thread and is cancelled if the result arrives after a pause or stop.
	 * The original request can still finish. Call on the render thread.
	 */
	@ApiStatus.AvailableSince("2.20.0")
	public <V> CompletableFuture<V> scoped(CompletionStage<V> request) {
		Threads.assertRender();
		CompletableFuture<V> result = new CompletableFuture<>();
		if (!active()) result.cancel(false);
		else watch(() -> request, (value, failure) -> {
			if (failure == null) result.complete(value);
			else result.completeExceptionally(failure);
		}, ignored -> result.cancel(false));
		return result;
	}

	/**
	 * Opens a container for this job and delivers its result as in {@link #whenActive}. A late view
	 * opened by this job is closed, leaving the player's own containers alone.
	 */
	@ApiStatus.AvailableSince("2.20.0")
	public void openContainer(BlockPos pos, int timeoutTicks, Placement.Options options, BiConsumer<Containers.View, Throwable> action) {
		Threads.assertRender();
		if (!active()) return;
		Job<T> opener = current;
		watch(() -> Myriad.containers().open(opener, pos, timeoutTicks, options), action, view -> {
			if (view != null && view.opener() == opener && view.isOpen()) view.close();
		});
	}

	private <V> void watch(Supplier<CompletionStage<V>> future, BiConsumer<V, Throwable> action, @Nullable Consumer<@Nullable V> stale) {
		JobNode<?> run = (JobNode<?>) current;
		int pauses = run.pauses;
		future.get().whenComplete((value, failure) -> {
			Runnable deliver = () -> {
				try {
					if (current == run && run.pauses == pauses && active()) action.accept(value, failure);
					else if (stale != null) stale.accept(value);
				} catch (RuntimeException ex) {
					owner.error("Failed to handle " + run.name() + ": " + ex);
					if (current == run) run.cancel();
				}
			};
			if (Threads.isRender()) deliver.run();
			else Async.onRenderThread(deliver);
		});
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
