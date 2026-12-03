package dev.myriadclient.impl.service;

import dev.myriadclient.api.Myriad;
import dev.myriadclient.api.event.events.NotificationEvent;
import dev.myriadclient.api.module.Module;
import dev.myriadclient.api.service.Notifications;
import dev.myriadclient.api.ui.ThemeSettings;
import dev.myriadclient.api.ui.draw.Animated;
import dev.myriadclient.api.ui.draw.Canvas;
import dev.myriadclient.api.ui.draw.FontFamily;
import dev.myriadclient.api.ui.widget.Label;
import dev.myriadclient.api.util.ColorUtil;
import dev.myriadclient.impl.MyriadImpl;
import dev.myriadclient.impl.render.UiRenderer;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Toasts, stacked bottom-right, sliding in like mako/dunst notifications. Each one is also kept in the
 * {@link NotificationHistory} as it showed, for the Notifications window.
 */
public final class NotificationManager implements Notifications {
	private static final int MAX = 6;
	private static final float WIDTH = 150;
	/** Core's addon id: the source of what no addon sent. */
	private static final String CORE = "myriad";
	/** Packages that aren't an addon's, skipped when looking for whose code sent a notification. */
	private static final String[] NOT_ADDONS = {"dev.myriadclient.api.", "dev.myriadclient.impl.", "java.", "jdk.", "sun.", "net.minecraft.",
		"com.mojang.", "net.fabricmc.", "org.spongepowered."};

	private final List<Entry> entries = new ArrayList<>();
	/** In memory only until Myriad starts ({@link #keepHistoryIn}): the test harness never writes one. */
	private volatile NotificationHistory history = new NotificationHistory(null);

	/** Keeps the history in {@code file} from now on (once, as Myriad starts). */
	public void keepHistoryIn(Path file) {
		history = new NotificationHistory(file);
	}

	/** Every notification shown, kept across sessions. */
	public NotificationHistory history() {
		return history;
	}

	/**
	 * Three numbers in a row (x y z, or x, y, z): a place in the world. A toast never shows one, whoever sent it, as a
	 * stream or a screenshot would give it away (a base, a stash).
	 */
	private static final Pattern COORDS = Pattern.compile("(?<![\\w.])-?\\d+(?:\\.\\d+)?(?:,\\s*|\\s+)-?\\d+(?:\\.\\d+)?(?:,\\s*|\\s+)-?\\d+(?:\\.\\d+)?(?![\\w.])");

	/** {@code text} with any coordinates in it hidden (see COORDS). */
	public static String withoutCoords(String text) {
		return text == null ? "" : COORDS.matcher(text).replaceAll("(location hidden)");
	}

	@Override
	public void send(String title, String message, Level level, long durationMs, String key) {
		String shownTitle = withoutCoords(title), shownMessage = withoutCoords(message);
		show(shownTitle, shownMessage, level, durationMs, key, sourceOf(title));
		// Outside the lock: a listener may send a notification of its own.
		if (Myriad.isReady()) Myriad.events().post(new NotificationEvent(shownTitle, shownMessage, level));
	}

	private synchronized void show(String title, String message, Level level, long durationMs, String key, String source) {
		long now = System.currentTimeMillis();
		NotificationHistory h = history;
		for (Entry e : entries) {
			// The same key replaces; the same notification again while it's still up is counted on it ("×3"), not stacked.
			boolean same = e.title.equals(title) && e.message.equals(message) && e.level == level;
			if (key != null ? key.equals(e.key) : e.key == null && same && now <= e.expires) {
				boolean up = now <= e.expires;
				e.count = same ? e.count + 1 : 1;
				e.title = title;
				e.message = message;
				e.level = level;
				e.expires = now + durationMs;
				// Its history entry says what it shows now; one that had gone and comes back is a new entry.
				e.historyId = up ? h.update(e.historyId, level, title, message, source, e.count) : h.add(level, title, message, source, e.count);
				return;
			}
		}
		Entry e = new Entry(title, message, level, now + durationMs, key);
		e.historyId = h.add(level, title, message, source, 1);
		entries.add(e);
		while (entries.size() > MAX) entries.removeFirst();
	}

	/**
	 * The addon a notification comes from: the one whose module it's titled after (a module's own notices are, and so
	 * are core's about one, a job's say), else the one whose code sent it, else core.
	 */
	private static String sourceOf(String title) {
		MyriadImpl myriad = MyriadImpl.get();
		if (myriad == null) return CORE;
		Module named = null;
		int matches = 0;
		for (Module m : myriad.modules()) {
			if (!m.name().equals(title)) continue;
			named = m;
			matches++;
		}
		if (matches == 1) return ownerOf(myriad, named);
		// Only when it's needed: a walk up the stack costs a few microseconds.
		String caller = StackWalker.getInstance().walk(frames -> frames.map(StackWalker.StackFrame::getClassName)
			.filter(NotificationManager::isAddonClass).map(myriad.addonLoader()::addonOf).filter(Objects::nonNull).findFirst().orElse(null));
		if (named == null) return caller != null ? caller : CORE;
		// Two modules of that name (an addon's and a bridged client's): the one whose addon sent it, if either's did.
		for (Module m : myriad.modules()) if (m.name().equals(title) && ownerOf(myriad, m).equals(caller)) return caller;
		return ownerOf(myriad, named);
	}

	private static String ownerOf(MyriadImpl myriad, Module m) {
		String owner = myriad.modules().ownerOf(m);
		return owner != null ? owner : CORE;
	}

	private static boolean isAddonClass(String className) {
		for (String p : NOT_ADDONS) if (className.startsWith(p)) return false;
		return true;
	}

	/** The notifications up now, as "title: message", with "×n" when one was sent again while showing (for tests). */
	public synchronized List<String> showing() {
		long now = System.currentTimeMillis();
		List<String> out = new ArrayList<>();
		for (Entry e : entries) if (now <= e.expires) out.add(e.title + ": " + e.message + (e.count > 1 ? " ×" + e.count : ""));
		return out;
	}

	/** A level's colour in {@code theme}: the accent for info, green, yellow, red. */
	public static int levelColor(Level level, ThemeSettings theme) {
		return switch (level) {
			case INFO -> theme.accent.argb();
			case SUCCESS -> theme.green.argb();
			case WARNING -> theme.yellow.argb();
			case ERROR -> theme.red.argb();
		};
	}

	/** A level's glyph (a {@link FontFamily#MONO} one). */
	public static String levelIcon(Level level) {
		return switch (level) {
			case INFO -> "";
			case SUCCESS -> "";
			case WARNING -> "";
			case ERROR -> "";
		};
	}

	/** Draws the stack anchored to the bottom-right of a {@code screenW}×{@code screenH} (UI units) area. */
	public synchronized void render(Canvas c, float screenW, float screenH, float bottomInset) {
		if (entries.isEmpty()) return;
		ThemeSettings theme = Myriad.ui().theme();
		long now = System.currentTimeMillis();
		float y = screenH - bottomInset - 6;
		float size = c.defaultFontSize();
		for (Iterator<Entry> it = entries.reversed().iterator(); it.hasNext(); ) {
			Entry e = it.next();
			boolean expired = now > e.expires;
			e.slide.animateTo(expired ? 0 : 1, 260, theme.bezier());
			float t = e.slide.get();
			if (expired && t <= 0.01f) continue;
			List<String> lines = Label.wrap(c, FontFamily.SANS, size * 0.95f, e.message, WIDTH - 22);
			float lh = c.textHeight(FontFamily.SANS, size * 0.95f);
			float h = 8 + c.textHeight(FontFamily.SANS_BOLD, size) + 2 + lines.size() * lh + 6;
			float x = screenW - 6 - WIDTH * t;
			y -= h * Math.min(1, t * 1.5f);
			c.push();
			c.alpha(t);
			if (theme.shadow.get()) c.shadow(x, y, WIDTH, h, theme.rounding.get(), 10, ColorUtil.fade(theme.shadowColor.argb(), 0.7f));
			c.backdrop(x, y, WIDTH, h, theme.rounding.get(), 1);
			UiRenderer.surface(c, x, y, WIDTH, h, theme.rounding.get(), theme.windowBackground.argb());
			// A window's look: the active border round it, the level shown by the icon's colour.
			c.gradientOutline(x, y, WIDTH, h, theme.rounding.get(), Math.max(1, theme.borderSize.get()), theme.activeBorderFrom.argb(),
				theme.activeBorderTo.argb(), theme.borderAngle.get().floatValue());
			int accent = levelColor(e.level, theme);
			c.text(FontFamily.MONO, size, levelIcon(e.level), x + 7, y + 6, accent);
			c.text(FontFamily.SANS_BOLD, size, e.title, x + 18, y + 6, theme.text.argb());
			if (e.count > 1) {
				String count = "×" + e.count;
				c.text(FontFamily.SANS, size * 0.95f, count, x + WIDTH - 6 - c.textWidth(FontFamily.SANS, size * 0.95f, count), y + 6, theme.textDim.argb());
			}
			float ly = y + 6 + c.textHeight(FontFamily.SANS_BOLD, size) + 2;
			for (String line : lines) {
				c.text(FontFamily.SANS, size * 0.95f, line, x + 18, ly, theme.textDim.argb());
				ly += lh;
			}
			c.pop();
			y -= 4;
		}
		entries.removeIf(e -> now > e.expires && e.slide.get() <= 0.01f);
	}

	private static final class Entry {
		String title, message, key;
		Level level;
		long expires;
		/** How many times it was sent while showing (see {@link #send}). */
		int count = 1;
		/** Its entry in the history, updated while it shows. */
		long historyId;
		final Animated slide = new Animated(0);

		Entry(String title, String message, Level level, long expires, String key) {
			this.title = title;
			this.message = message;
			this.level = level;
			this.expires = expires;
			this.key = key;
		}
	}
}
