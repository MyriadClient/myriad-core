package dev.myriadclient.impl.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.myriadclient.api.service.Notifications;
import dev.myriadclient.api.util.Async;
import dev.myriadclient.impl.config.JsonFiles;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Every toast Myriad showed, as it showed (coordinates already hidden), kept across sessions in
 * {@code myriad/notifications.json}: the last {@value #MAX_ENTRIES}, none older than {@value #MAX_DAYS} days. The file
 * is read the first time the history is wanted (the Notifications window, or the first save), in the background; what's
 * recorded before then goes after what it holds. It's written in the background a few seconds after a change, never by
 * the render thread, and once more as the game stops. A file that can't be read is set aside ({@link JsonFiles#read})
 * and the history goes on without it; an entry that can't be read is skipped.
 */
public final class NotificationHistory {
	private static final Logger LOG = LoggerFactory.getLogger("Myriad/Notifications");
	/** The most entries kept; the oldest go first. */
	static final int MAX_ENTRIES = 500;
	/** How long an entry is kept. */
	public static final int MAX_DAYS = 7;
	static final long MAX_AGE_MS = MAX_DAYS * 24L * 60 * 60 * 1000;
	/** A title or text longer than this is cut short (a toast that long is an addon's mistake, not something to keep). */
	static final int MAX_TEXT = 2000;
	/** How long after a change the file is written: changes in between go in the same write. */
	private static final long SAVE_DELAY_MS = 5000;
	private static final int FORMAT = 1;

	/**
	 * One notification as it showed: when (the last time, if it was sent again while up), how it was marked, its title
	 * and text, the addon it came from ({@code source}, an addon id), and how many times it was sent while showing.
	 * {@code id} tells entries apart in this session only.
	 */
	public record Entry(long id, long time, Notifications.Level level, String title, String message, String source, int count) {
	}

	private final @Nullable Path file;
	private final Executor io;
	private final long saveDelayMs;
	private final LongSupplier clock;
	/** Everything, oldest first, once the file was read; null until then. */
	private @Nullable List<Entry> entries;
	/** What was recorded before the file was read, oldest first: it goes after what the file holds. */
	private final List<Entry> early = new ArrayList<>();
	private long nextId = 1;
	private boolean reading, dirty, saveQueued;
	/** Changes with every change, for a window to notice. */
	private volatile long revision;
	/** One write at a time: a scheduled save and the one as the game stops may meet. */
	private final Object writing = new Object();

	/** A history kept in {@code file}, or only in memory if it's null (the test harness). */
	public NotificationHistory(@Nullable Path file) {
		this(file, Async.executor(), SAVE_DELAY_MS, System::currentTimeMillis);
	}

	/** For tests: {@code saveDelayMs} below 0 never saves by itself, only through {@link #saveNow}. */
	NotificationHistory(@Nullable Path file, Executor io, long saveDelayMs, LongSupplier clock) {
		this.file = file;
		this.io = io;
		this.saveDelayMs = saveDelayMs;
		this.clock = clock;
	}

	/** Records a notification that just showed; returns its id, for {@link #update}. */
	public synchronized long add(Notifications.Level level, String title, String message, String source, int count) {
		Entry e = new Entry(nextId++, clock.getAsLong(), level, cut(title), cut(message), source, count);
		live().add(e);
		changed();
		return e.id;
	}

	/**
	 * The notification recorded as {@code id} changed while it showed (sent again, or replaced by one with its key): its
	 * entry now says what it shows, as of now. Returns its id, a new one if it was cleared or dropped meanwhile.
	 */
	public synchronized long update(long id, Notifications.Level level, String title, String message, String source, int count) {
		List<Entry> list = live();
		for (int i = list.size() - 1; i >= 0; i--) {
			if (list.get(i).id != id) continue;
			// Moved to the end with its new time, so the list stays in time order.
			list.remove(i);
			list.add(new Entry(id, clock.getAsLong(), level, cut(title), cut(message), source, count));
			changed();
			return id;
		}
		return add(level, title, message, source, count);
	}

	/** Forgets every entry, the file's too (it's written empty). */
	public synchronized void clear() {
		entries = new ArrayList<>();
		early.clear();
		reading = false;
		changed();
	}

	/**
	 * Every entry, oldest first: only this session's until the file was read ({@link #load}). Entries are immutable, the
	 * list a copy.
	 */
	public synchronized List<Entry> entries() {
		List<Entry> list = live();
		trim(list);
		return List.copyOf(list);
	}

	/** Whether the file was read (or there's none). */
	public synchronized boolean loaded() {
		return entries != null;
	}

	/** Changes whenever the entries do (an entry added or changed, the file read, a clear). */
	public long revision() {
		return revision;
	}

	/** Reads the file in the background if it wasn't read yet; {@link #revision} changes once it is. */
	public void load() {
		synchronized (this) {
			if (entries != null || reading) return;
			reading = true;
		}
		io.execute(this::readNow);
	}

	/** Writes the file now on this thread if anything changed since the last write (as the game stops). */
	public void saveNow() {
		if (file == null) return;
		synchronized (this) {
			if (!dirty) return;
		}
		// What the file holds first, or this write would replace it with this session's alone.
		readNow();
		// The copy is taken under the write lock too, so an older copy is never written over a newer one.
		synchronized (writing) {
			JsonObject json;
			synchronized (this) {
				if (!dirty) return;
				dirty = false;
				json = toJson();
			}
			JsonFiles.write(file, json);
		}
	}

	private List<Entry> live() {
		return entries != null ? entries : early;
	}

	private void changed() {
		revision++;
		dirty = true;
		trim(live());
		if (file == null || saveQueued || saveDelayMs < 0) return;
		saveQueued = true;
		CompletableFuture.delayedExecutor(saveDelayMs, TimeUnit.MILLISECONDS, io).execute(() -> {
			synchronized (this) {
				saveQueued = false;
			}
			saveNow();
		});
	}

	/** Drops what's too old, then the oldest past the most kept. */
	private void trim(List<Entry> list) {
		long oldest = clock.getAsLong() - MAX_AGE_MS;
		int drop = 0;
		while (drop < list.size() && list.get(drop).time < oldest) drop++;
		drop = Math.max(drop, list.size() - MAX_ENTRIES);
		if (drop > 0) list.subList(0, drop).clear();
	}

	/** Reads the file (on the calling thread) if it wasn't read, putting what was recorded meanwhile after it. */
	private void readNow() {
		synchronized (this) {
			if (entries != null) return;
		}
		List<Read> read;
		try {
			read = file == null ? List.of() : JsonFiles.read(file).map(NotificationHistory::parse).orElse(List.of());
		} catch (RuntimeException e) {
			LOG.error("Could not read the notification history; going on without it", e);
			read = List.of();
		}
		synchronized (this) {
			if (entries != null) return;
			List<Entry> all = new ArrayList<>(read.size() + early.size());
			for (Read r : read) all.add(new Entry(nextId++, r.time, r.level, r.title, r.message, r.source, r.count));
			all.addAll(early);
			early.clear();
			trim(all);
			entries = all;
			reading = false;
			revision++;
		}
	}

	/** An entry as the file holds it, before it's given an id. */
	private record Read(long time, Notifications.Level level, String title, String message, String source, int count) {
	}

	/** The entries in {@code json}, skipping any it can't make sense of; none if it isn't a history at all. */
	private static List<Read> parse(JsonElement json) {
		List<Read> out = new ArrayList<>();
		if (!json.isJsonObject() || !json.getAsJsonObject().has("entries") || !json.getAsJsonObject().get("entries").isJsonArray()) {
			LOG.warn("The notification history isn't one Myriad wrote; starting it afresh");
			return out;
		}
		for (JsonElement e : json.getAsJsonObject().getAsJsonArray("entries")) {
			try {
				JsonObject o = e.getAsJsonObject();
				Notifications.Level level = Notifications.Level.valueOf(o.get("level").getAsString().toUpperCase(Locale.ROOT));
				out.add(new Read(o.get("time").getAsLong(), level, cut(o.get("title").getAsString()), cut(o.get("message").getAsString()),
					o.has("source") ? o.get("source").getAsString() : "myriad", o.has("count") ? Math.max(1, o.get("count").getAsInt()) : 1));
			} catch (RuntimeException ignored) {
				// One unreadable entry costs only itself.
			}
		}
		// Kept in time order whatever the file says, so trimming drops the oldest.
		out.sort((a, b) -> Long.compare(a.time, b.time));
		return out;
	}

	private JsonObject toJson() {
		JsonArray list = new JsonArray();
		for (Entry e : live()) {
			JsonObject o = new JsonObject();
			o.addProperty("time", e.time);
			o.addProperty("level", e.level.name().toLowerCase(Locale.ROOT));
			o.addProperty("title", e.title);
			o.addProperty("message", e.message);
			o.addProperty("source", e.source);
			if (e.count > 1) o.addProperty("count", e.count);
			list.add(o);
		}
		JsonObject json = new JsonObject();
		json.addProperty("_format", FORMAT);
		json.add("entries", list);
		return json;
	}

	private static String cut(String text) {
		return text.length() <= MAX_TEXT ? text : text.substring(0, MAX_TEXT - 1) + "…";
	}
}
