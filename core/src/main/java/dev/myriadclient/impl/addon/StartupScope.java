package dev.myriadclient.impl.addon;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;

/** Tracks non-registry resources on the thread running an addon phase, including calls via Myriad itself. */
public final class StartupScope {
	private static final Logger LOG = LoggerFactory.getLogger("Myriad/Addons");
	private static final ThreadLocal<StartupScope> CURRENT = new ThreadLocal<>();
	private final ArrayDeque<Runnable> undo = new ArrayDeque<>();

	public static StartupScope current() {
		return CURRENT.get();
	}

	void run(Runnable phase) {
		CURRENT.set(this);
		try {
			phase.run();
		} finally {
			CURRENT.remove();
		}
	}

	public void add(Runnable cleanup) {
		undo.push(cleanup);
	}

	void commit() {
		undo.clear();
	}

	void rollback() {
		while (!undo.isEmpty()) {
			try {
				undo.pop().run();
			} catch (Throwable t) {
				LOG.error("Addon cleanup failed", t);
			}
		}
	}
}
