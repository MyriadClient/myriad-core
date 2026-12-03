package dev.myriadclient.impl.service;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.myriadclient.api.service.Notifications.Level;
import dev.myriadclient.impl.service.NotificationHistory.Entry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** {@link NotificationHistory}: what's kept, for how long, and that it survives a restart and a broken file. */
class NotificationHistoryTest {
	private static final long DAY = 24L * 60 * 60 * 1000;

	@TempDir
	Path dir;
	private final AtomicLong now = new AtomicLong(1_764_590_000_000L);

	private Path file() {
		return dir.resolve("notifications.json");
	}

	/** Read and written on the calling thread, saved only when asked, on a clock the test moves. */
	private NotificationHistory history() {
		return new NotificationHistory(file(), Runnable::run, -1, now::get);
	}

	private static List<String> titles(NotificationHistory h) {
		return h.entries().stream().map(Entry::title).toList();
	}

	@Test
	void keepsTheNewestUpToTheMost() {
		NotificationHistory h = history();
		h.load();
		for (int i = 0; i < NotificationHistory.MAX_ENTRIES + 50; i++) {
			now.addAndGet(1000);
			h.add(Level.INFO, "n" + i, "", "myriad", 1);
		}
		List<String> titles = titles(h);
		assertEquals(NotificationHistory.MAX_ENTRIES, titles.size());
		assertEquals("n50", titles.getFirst());
		assertEquals("n" + (NotificationHistory.MAX_ENTRIES + 49), titles.getLast());
	}

	@Test
	void dropsWhatsOlderThanTheMostDays() {
		NotificationHistory h = history();
		h.load();
		h.add(Level.INFO, "old", "", "myriad", 1);
		now.addAndGet(NotificationHistory.MAX_DAYS * DAY - 1000);
		h.add(Level.INFO, "recent", "", "myriad", 1);
		assertEquals(List.of("old", "recent"), titles(h));
		now.addAndGet(2000);
		assertEquals(List.of("recent"), titles(h));
		h.saveNow();
		// Nor does it come back from the file a week later.
		now.addAndGet(NotificationHistory.MAX_DAYS * DAY);
		NotificationHistory later = history();
		later.load();
		assertTrue(later.entries().isEmpty());
	}

	@Test
	void roundTripsThroughTheFile() {
		NotificationHistory h = history();
		h.load();
		h.add(Level.WARNING, "Printer", "Out of obsidian · (location hidden)", "myriad-essentials", 3);
		now.addAndGet(1000);
		h.add(Level.ERROR, "Hooks", "Placement (example-addon) failed: “quotes” and\nlines", "myriad", 1);
		now.addAndGet(1000);
		h.add(Level.SUCCESS, "Theme", "Applied Nord", "myriad", 1);
		h.saveNow();

		NotificationHistory again = history();
		assertFalse(again.loaded());
		again.load();
		assertTrue(again.loaded());
		List<Entry> before = h.entries(), after = again.entries();
		assertEquals(before.size(), after.size());
		for (int i = 0; i < before.size(); i++) {
			Entry a = before.get(i), b = after.get(i);
			assertEquals(a.time(), b.time());
			assertEquals(a.level(), b.level());
			assertEquals(a.title(), b.title());
			assertEquals(a.message(), b.message());
			assertEquals(a.source(), b.source());
			assertEquals(a.count(), b.count());
		}
	}

	@Test
	void whatWasRecordedBeforeTheFileWasReadGoesAfterIt() {
		NotificationHistory first = history();
		first.add(Level.INFO, "a", "", "myriad", 1);
		first.add(Level.INFO, "b", "", "myriad", 1);
		first.saveNow();

		now.addAndGet(60_000);
		NotificationHistory next = history();
		next.add(Level.INFO, "c", "", "myriad", 1);
		// Not read yet: only this session's.
		assertEquals(List.of("c"), titles(next));
		// Saving reads the file first, so it isn't replaced by this session's alone.
		next.saveNow();
		assertEquals(List.of("a", "b", "c"), titles(next));
		NotificationHistory third = history();
		third.load();
		assertEquals(List.of("a", "b", "c"), titles(third));
	}

	@Test
	void anUpdateChangesTheEntryAndMovesItToNow() {
		NotificationHistory h = history();
		h.load();
		long id = h.add(Level.INFO, "Search", "Covered 10%", "myriad", 1);
		now.addAndGet(1000);
		h.add(Level.INFO, "Other", "", "myriad", 1);
		now.addAndGet(1000);
		assertEquals(id, h.update(id, Level.INFO, "Search", "Covered 40%", "myriad", 2));
		Entry last = h.entries().getLast();
		assertEquals("Covered 40%", last.message());
		assertEquals(2, last.count());
		assertEquals(now.get(), last.time());
		assertEquals(List.of("Other", "Search"), titles(h));
		// Cleared meanwhile: it comes back as a new entry.
		h.clear();
		assertNotEquals(id, h.update(id, Level.INFO, "Search", "Covered 50%", "myriad", 1));
		assertEquals(List.of("Search"), titles(h));
	}

	@Test
	void aClearEmptiesTheFileToo() {
		NotificationHistory h = history();
		h.add(Level.INFO, "a", "", "myriad", 1);
		h.saveNow();
		NotificationHistory next = history();
		next.clear();
		next.saveNow();
		NotificationHistory third = history();
		third.load();
		assertTrue(third.entries().isEmpty());
	}

	@Test
	void aBrokenFileIsSetAsideAndTheHistoryGoesOn() throws Exception {
		Files.writeString(file(), "{\"entries\": [ {\"time\": 1, \"lev");
		NotificationHistory h = history();
		assertDoesNotThrow(h::load);
		assertTrue(h.loaded());
		assertTrue(h.entries().isEmpty());
		assertTrue(Files.exists(dir.resolve("notifications.json.broken")));
		h.add(Level.INFO, "after", "", "myriad", 1);
		h.saveNow();
		NotificationHistory next = history();
		next.load();
		assertEquals(List.of("after"), titles(next));
	}

	@Test
	void unreadableEntriesAreSkippedAndAStrangeFileReadsAsEmpty() throws Exception {
		long t = now.get();
		Files.writeString(file(), "{\"_format\": 1, \"entries\": ["
			+ "{\"time\": " + t + ", \"level\": \"warning\", \"title\": \"Good\", \"message\": \"kept\", \"source\": \"x\"},"
			+ "{\"time\": " + t + ", \"level\": \"loud\", \"title\": \"Bad level\", \"message\": \"\"},"
			+ "{\"level\": \"info\", \"title\": \"No time\", \"message\": \"\"},"
			+ "\"not an entry\","
			+ "{\"time\": " + (t - 1) + ", \"level\": \"info\", \"title\": \"Earlier\", \"message\": \"\"}"
			+ "]}");
		NotificationHistory h = history();
		h.load();
		assertEquals(List.of("Earlier", "Good"), titles(h));
		assertEquals("myriad", h.entries().getFirst().source());
		assertEquals(Level.WARNING, h.entries().getLast().level());

		Files.writeString(file(), "[1, 2, 3]");
		NotificationHistory strange = history();
		strange.load();
		assertTrue(strange.entries().isEmpty());
	}

	@Test
	void writesOnlyWhatChangedAndCutsWhatsTooLong() throws Exception {
		NotificationHistory h = history();
		h.saveNow();
		assertFalse(Files.exists(file()), "nothing recorded, nothing written");
		h.add(Level.INFO, "Long", "x".repeat(NotificationHistory.MAX_TEXT * 2), "myriad", 1);
		assertEquals(NotificationHistory.MAX_TEXT, h.entries().getFirst().message().length());
		h.saveNow();
		JsonObject json = JsonParser.parseString(Files.readString(file())).getAsJsonObject();
		assertEquals(1, json.getAsJsonArray("entries").size());
		assertEquals("info", json.getAsJsonArray("entries").get(0).getAsJsonObject().get("level").getAsString());
	}

	@Test
	void anInMemoryHistoryNeverWrites() {
		NotificationHistory h = new NotificationHistory(null, Runnable::run, -1, now::get);
		h.add(Level.INFO, "a", "", "myriad", 1);
		h.saveNow();
		h.load();
		assertEquals(List.of("a"), titles(h));
		assertFalse(Files.exists(file()));
	}

	@Test
	void theManagerKeepsWhatItShowedOncePerToast() {
		NotificationManager m = new NotificationManager();
		m.send("Printer", "Box left at 120 64 -3500", Level.WARNING, 4000, null);
		m.send("Printer", "Box left at 120 64 -3500", Level.WARNING, 4000, null);
		m.send("Search", "Covered 10%", Level.INFO, 3000, "search");
		m.send("Search", "Covered 40%", Level.INFO, 3000, "search");
		List<Entry> kept = m.history().entries();
		assertEquals(2, kept.size());
		assertEquals("Box left at (location hidden)", kept.get(0).message());
		assertEquals(2, kept.get(0).count());
		assertEquals("Covered 40%", kept.get(1).message());
		assertEquals("myriad", kept.get(1).source());
	}
}
