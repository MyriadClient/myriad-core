package dev.myriadclient.api.setting;

import dev.myriadclient.api.event.Subscription;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/** Render thread only. Removals take effect immediately, additions start with the next change. */
final class ChangeListeners<T> {
	private final List<Consumer<T>> listeners = new ArrayList<>(1);
	private int dispatching;
	private boolean compact;

	void add(Consumer<T> listener) {
		listeners.add(Objects.requireNonNull(listener));
	}

	Subscription watch(Consumer<T> listener) {
		Objects.requireNonNull(listener);
		class Watch implements Consumer<T>, Subscription {
			@Override public void accept(T value) { listener.accept(value); }

			@Override
			public void unsubscribe() {
				int i = listeners.indexOf(this);
				if (i < 0) return;
				if (dispatching == 0) listeners.remove(i);
				else {
					listeners.set(i, null);
					compact = true;
				}
			}
		}
		Watch watch = new Watch();
		add(watch);
		return watch;
	}

	void fire(T value) {
		dispatching++;
		try {
			for (int i = 0, end = listeners.size(); i < end; i++) {
				Consumer<T> listener = listeners.get(i);
				if (listener != null) listener.accept(value);
			}
		} finally {
			if (--dispatching == 0 && compact) {
				listeners.removeIf(Objects::isNull);
				compact = false;
			}
		}
	}
}
