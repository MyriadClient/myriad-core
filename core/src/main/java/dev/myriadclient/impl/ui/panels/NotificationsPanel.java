package dev.myriadclient.impl.ui.panels;

import dev.myriadclient.api.Myriad;
import dev.myriadclient.api.service.Notifications;
import dev.myriadclient.api.ui.Icons;
import dev.myriadclient.api.ui.TitleControl;
import dev.myriadclient.api.ui.WidgetPanel;
import dev.myriadclient.api.ui.draw.Canvas;
import dev.myriadclient.api.ui.draw.FontFamily;
import dev.myriadclient.api.ui.widget.Button;
import dev.myriadclient.api.ui.widget.Dropdown;
import dev.myriadclient.api.ui.widget.EmptyState;
import dev.myriadclient.api.ui.widget.HBox;
import dev.myriadclient.api.ui.widget.Heading;
import dev.myriadclient.api.ui.widget.Label;
import dev.myriadclient.api.ui.widget.TextField;
import dev.myriadclient.api.ui.widget.VBox;
import dev.myriadclient.api.ui.widget.Widget;
import dev.myriadclient.impl.MyriadImpl;
import dev.myriadclient.impl.service.NotificationHistory;
import dev.myriadclient.impl.service.NotificationHistory.Entry;
import dev.myriadclient.impl.service.NotificationManager;
import dev.myriadclient.impl.ui.WindowManager;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Every toast Myriad showed, kept across sessions ({@link NotificationHistory}), newest first under the day it showed:
 * found again by where it came from, how it was marked and what it said, and cleared from the title bar. A toast is gone
 * a moment after it shows; this is where to read it again.
 */
final class NotificationsPanel extends WidgetPanel {
	/** How many rows show at first, and how many more each "Show more" adds. */
	private static final int PAGE = 100;
	/**
	 * How often the list follows new notifications, in ticks: a toast that updates itself every tick (a progress) would
	 * otherwise rebuild it every tick. A changed filter shows at once.
	 */
	private static final int FOLLOW_TICKS = 10;
	private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ENGLISH);
	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.ENGLISH);
	private static final DateTimeFormatter DAY_OF_YEAR = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", Locale.ENGLISH);
	private static final DateTimeFormatter FULL = DateTimeFormatter.ofPattern("EEE d MMM yyyy, HH:mm:ss", Locale.ENGLISH);

	private final NotificationHistory history = MyriadImpl.get().notificationManager().history();
	/** The history as last read (oldest first), the sources in it, and the revision read. */
	private List<Entry> all = List.of();
	private List<Source> sources = List.of(Source.ALL);
	/** What the source filter calls each source (the dropdown asks every frame). */
	private Map<Source, String> sourceNames = Map.of();
	private long readRevision = -1;
	private final List<TitleControl> titleControls = List.of(
		TitleControl.button(() -> Icons.TRASH, this::askClear, () -> "Clear the history").visible(() -> !all.isEmpty()));
	private String query = "";
	private Source source = Source.ALL;
	private Shown level = Shown.ALL;
	private int limit = PAGE;
	/** The rows, refilled when the filters or the history change; their widgets kept while they stay listed. */
	private VBox list;
	private final Map<Entry, Row> rows = new IdentityHashMap<>();
	private String listedFilters = "";
	private boolean listedLoaded;
	private int sinceRefill;

	/** What the source filter lets through: everything, an addon's (a {@code null} title), or one title's from an addon. */
	private record Source(@Nullable String addon, @Nullable String title) {
		static final Source ALL = new Source(null, null);

		boolean accepts(Entry e) {
			return (addon == null || addon.equals(e.source())) && (title == null || title.equals(e.title()));
		}
	}

	/** What the level filter lets through. */
	private enum Shown {
		ALL("Every level", null), INFO("Info", Notifications.Level.INFO), SUCCESS("Success", Notifications.Level.SUCCESS),
		WARNING("Warnings", Notifications.Level.WARNING), ERROR("Errors", Notifications.Level.ERROR);

		final String label;
		final Notifications.@Nullable Level level;

		Shown(String label, Notifications.@Nullable Level level) {
			this.label = label;
			this.level = level;
		}
	}

	@Override
	public String title() {
		return "Notifications";
	}

	@Override
	public String subtitle() {
		return all.isEmpty() ? null : all.size() + " kept";
	}

	@Override
	public String icon() {
		return Icons.BELL;
	}

	@Override
	public List<TitleControl> titleControls() {
		return titleControls;
	}

	@Override
	protected void build(VBox content) {
		history.load();
		read();
		HBox filters = new HBox(4);
		filters.addWeighted(new TextField(() -> query).search().placeholder("Search notifications").onChange(q -> query = q), 1);
		filters.addFixed(new Dropdown<>(() -> sources, () -> source, s -> source = s, s -> sourceNames.getOrDefault(s, "Every source"))
			.tooltip("Where they came from"), 96);
		filters.addFixed(new Dropdown<>(() -> List.of(Shown.values()), () -> level, l -> level = l, l -> l.label).tooltip("How they were marked"), 76);
		content.add(filters);
		list = content.add(new VBox(4, 0));
		refill();
	}

	@Override
	public void tick() {
		if (list == null) return;
		sinceRefill++;
		long revision = history.revision();
		boolean follow = revision != readRevision && (sinceRefill >= FOLLOW_TICKS || history.loaded() != listedLoaded);
		if (!follow && filters().equals(listedFilters)) return;
		if (revision != readRevision) read();
		refill();
	}

	/** Takes a fresh copy of the history and the sources in it; a source filter that's no longer there goes back to all. */
	private void read() {
		readRevision = history.revision();
		all = history.entries();
		// Core first, then the addons by name; each one's titles by name under it, with the addon itself when there's more than one.
		Map<String, Set<String>> titles = new TreeMap<>(Comparator.comparing((String a) -> !a.equals("myriad")).thenComparing(a -> AddonNames.of(a).toLowerCase(Locale.ROOT)));
		for (Entry e : all) titles.computeIfAbsent(e.source(), k -> new LinkedHashSet<>()).add(e.title());
		List<Source> out = new ArrayList<>();
		out.add(Source.ALL);
		titles.forEach((addon, names) -> {
			if (titles.size() > 1) out.add(new Source(addon, null));
			names.stream().sorted(String.CASE_INSENSITIVE_ORDER).forEach(t -> out.add(new Source(addon, t)));
		});
		sources = List.copyOf(out);
		Map<Source, String> names = new HashMap<>();
		for (Source s : sources) names.put(s, name(s));
		sourceNames = names;
		if (!sources.contains(source)) source = Source.ALL;
	}

	private String filters() {
		return query.strip().toLowerCase(Locale.ROOT) + '\0' + source + '\0' + level + '\0' + limit;
	}

	/** Lists the entries the filters let through, newest first under their day, up to {@link #limit}. */
	private void refill() {
		listedFilters = filters();
		listedLoaded = history.loaded();
		sinceRefill = 0;
		list.clear();
		String q = query.strip().toLowerCase(Locale.ROOT);
		ZoneId zone = ZoneId.systemDefault();
		LocalDate today = LocalDate.now(zone), day = null;
		Map<Entry, Row> kept = new IdentityHashMap<>();
		int matching = 0, shown = 0;
		int[] onDay = null;
		for (int i = all.size() - 1; i >= 0; i--) {
			Entry e = all.get(i);
			if (!accepts(e, q) || matching++ >= limit) continue;
			LocalDate d = Instant.ofEpochMilli(e.time()).atZone(zone).toLocalDate();
			if (!d.equals(day)) {
				day = d;
				int[] count = onDay = new int[1];
				list.add(new Heading(dayName(d, today)).hint(() -> String.valueOf(count[0])));
			}
			onDay[0]++;
			shown++;
			Row row = rows.get(e);
			if (row == null) row = new Row(e);
			kept.put(e, row);
			list.add(row);
		}
		rows.clear();
		rows.putAll(kept);
		if (all.isEmpty()) {
			list.add(new EmptyState(Icons.BELL, listedLoaded ? "No notifications" : "Reading…",
				"What modules and Myriad say in the corner of the screen is kept here for " + NotificationHistory.MAX_DAYS + " days."));
		} else if (matching == 0) {
			list.add(new Label("No notification matches.").dim());
		}
		if (matching > shown) list.add(new Button("Show " + Math.min(PAGE, matching - shown) + " more", () -> limit += PAGE).quiet());
	}

	private boolean accepts(Entry e, String q) {
		if (!source.accepts(e) || level.level != null && e.level() != level.level) return false;
		return q.isEmpty() || e.title().toLowerCase(Locale.ROOT).contains(q) || e.message().toLowerCase(Locale.ROOT).contains(q)
			|| AddonNames.of(e.source()).toLowerCase(Locale.ROOT).contains(q);
	}

	/** A source as the filter lists it: a title alone, unless two addons use it. */
	private String name(Source s) {
		if (s.addon == null) return "Every source";
		if (s.title == null) return "All from " + AddonNames.of(s.addon);
		for (Source other : sources) {
			if (other != s && s.title.equals(other.title) && !s.addon.equals(other.addon)) return s.title + " · " + AddonNames.of(s.addon);
		}
		return s.title;
	}

	private static String dayName(LocalDate d, LocalDate today) {
		if (d.equals(today)) return "Today";
		if (d.equals(today.minusDays(1))) return "Yesterday";
		return (d.getYear() == today.getYear() ? DAY : DAY_OF_YEAR).format(d);
	}

	private void askClear() {
		int here = window() != null ? window().workspace() : Myriad.ui().activeWorkspace();
		((WindowManager) Myriad.ui()).confirmDanger(here, "Clear notifications", "Forget every notification kept here? They can't be brought back.",
			"Clear", history::clear);
	}

	/**
	 * One notification as its toast showed it: the level's glyph in its colour, the title (with "×3" when it was sent again
	 * while up) and the time, the text wrapped under them. Where it came from and the full date are its tooltip.
	 */
	private static final class Row extends Widget {
		private static final float PAD_X = 6, PAD_Y = 4, GLYPH = 12;
		private final Entry e;
		private final String time;
		/** The text wrapped, for the width and size it was wrapped at (wrapped again only when either changes). */
		private List<String> lines = List.of();
		private float wrappedWidth = -1, wrappedSize = -1;

		Row(Entry e) {
			this.e = e;
			var at = Instant.ofEpochMilli(e.time()).atZone(ZoneId.systemDefault());
			time = TIME.format(at);
			tooltip = "From " + AddonNames.of(e.source()) + " · " + FULL.format(at);
		}

		private static float textSize(Canvas c) {
			return c.defaultFontSize() * 0.95f;
		}

		@Override
		protected float measure(Canvas c, float width) {
			float room = Math.max(1, width - PAD_X * 2 - GLYPH), size = textSize(c);
			if (room != wrappedWidth || size != wrappedSize) {
				lines = e.message().isEmpty() ? List.of() : Label.wrap(c, FontFamily.SANS, size, e.message(), room);
				wrappedWidth = room;
				wrappedSize = size;
			}
			float body = lines.isEmpty() ? 0 : 2 + lines.size() * c.textHeight(FontFamily.SANS, size);
			return PAD_Y + c.textHeight(FontFamily.SANS_BOLD, c.defaultFontSize()) + body + PAD_Y;
		}

		@Override
		public void render(Canvas c, float mx, float my) {
			var theme = theme();
			float size = c.defaultFontSize(), small = size * 0.85f, ty = y + PAD_Y, tx = x + PAD_X + GLYPH;
			float titleH = c.textHeight(FontFamily.SANS_BOLD, size), smallY = ty + (titleH - c.textHeight(FontFamily.SANS, small)) / 2;
			c.roundRect(x, y, width, height, 4, theme.surface.argb());
			c.text(FontFamily.MONO, size, NotificationManager.levelIcon(e.level()), x + PAD_X, ty, NotificationManager.levelColor(e.level(), theme));
			float tw = c.textWidth(FontFamily.SANS, small, time), right = x + width - PAD_X;
			c.text(FontFamily.SANS, small, time, right - tw, smallY, theme.textDim.argb());
			String count = e.count() > 1 ? "×" + e.count() : "";
			float cw = count.isEmpty() ? 0 : c.textWidth(FontFamily.SANS, small, count) + 4;
			String title = c.ellipsize(FontFamily.SANS_BOLD, size, e.title(), Math.max(0, right - tw - 6 - tx - cw));
			c.text(FontFamily.SANS_BOLD, size, title, tx, ty, theme.text.argb());
			if (!count.isEmpty()) c.text(FontFamily.SANS, small, count, tx + c.textWidth(FontFamily.SANS_BOLD, size, title) + 4, smallY, theme.textDim.argb());
			float ly = ty + titleH + 2, ts = textSize(c), lh = c.textHeight(FontFamily.SANS, ts);
			for (String line : lines) {
				c.text(FontFamily.SANS, ts, line, tx, ly, theme.textDim.argb());
				ly += lh;
			}
			offerTooltip(mx, my);
		}
	}
}
