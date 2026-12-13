package dev.myriadclient.api.module;

import com.google.gson.JsonObject;
import dev.myriadclient.api.Myriad;
import dev.myriadclient.api.event.Priority;
import dev.myriadclient.api.event.Subscribe;
import dev.myriadclient.api.event.Subscription;
import dev.myriadclient.api.event.events.ModuleToggleEvent;
import dev.myriadclient.api.event.events.TickEvent;
import dev.myriadclient.api.event.events.WorldEvent;
import dev.myriadclient.api.registry.Identified;
import dev.myriadclient.api.registry.MyriadId;
import dev.myriadclient.api.service.OwnerResources;
import dev.myriadclient.api.setting.BoolSetting;
import dev.myriadclient.api.setting.KeybindSetting;
import dev.myriadclient.api.setting.SavedSettings;
import dev.myriadclient.api.setting.Setting;
import dev.myriadclient.api.setting.SettingGroup;
import dev.myriadclient.api.setting.Settings;
import dev.myriadclient.api.ui.widget.Widget;
import dev.myriadclient.api.util.Client;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import org.jetbrains.annotations.ApiStatus;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * A toggleable feature. While enabled, the module is subscribed to the event bus, so {@code @Subscribe} methods
 * only run when it is on.
 *
 * <pre>{@code
 * public class Sprint extends Module {
 *     private final BoolSetting omni = sgGeneral.bool("Omnidirectional").build();
 *
 *     public Sprint() {
 *         super(Tags.MOVEMENT, "Sprint", "Sprints automatically.");
 *     }
 *
 *     @Subscribe
 *     private void onTick(TickEvent.Post e) { ... }
 * }
 * }</pre>
 *
 * Register it from your addon with {@code ctx.registerModule(new Sprint())}. Elsewhere (other modules, mixins, other
 * addons) reach it with {@link Modules#active(Class)}, which returns null while it's off or not installed.
 * <p>
 * Turning a module off also ends what it started through core, with it as the owner: its jobs, tick speed changes,
 * queued breaks, builds and placements, and the modules it {@linkplain Modules#suspend suspended}. Turning it on or
 * off posts a {@link ModuleToggleEvent} and saves the profile shortly after. Call the methods here on the render
 * thread.
 */
public abstract class Module implements Identified {
	/** The game client. Bound again when Myriad starts, in case this class loaded before the client existed. */
	protected static Minecraft mc = Minecraft.getInstance();
	private static final Logger LOG = LoggerFactory.getLogger("Myriad/Module");

	private final String name;
	private final String path;
	private final String description;
	private List<Tag> tags;
	private @Nullable ModuleGroup group;
	private @Nullable MyriadId id;
	private volatile boolean enabled;
	private boolean transitioning;
	private boolean abortEnable;
	private @Nullable Boolean profileEnabled;
	private @Nullable List<Setting<?>> overrides;
	/** Who holds the module off ({@link Modules#suspend}), by identity; and whether the player has it on meanwhile. */
	private final List<Object> suspenders = new ArrayList<>(0);
	private boolean onAfterSuspension;
	/** Failures in its mixins' guarded code since it was last turned on ({@link Modules#guard}). */
	final AtomicInteger guardFailures = new AtomicInteger();

	private record Binding(Runnable start, Runnable stop) {
	}

	private final List<Binding> bindings = new ArrayList<>(0);
	private int startedBindings;
	private @Nullable List<MyriadId> aliases;
	private List<String> formerNames = List.of();
	private List<Class<? extends Module>> conflicts = List.of();

	/** Every setting of the module, in groups: what its settings window shows and the profile saves. */
	public final Settings settings = new Settings();
	/** The "General" group, the first in the settings window and open by default: where most settings go. */
	protected final SettingGroup sgGeneral = settings.group("General");

	private final SettingGroup sgModule = settings.group("Module");
	/** The key that toggles the module (or holds it on, with {@link #holdMode}); unbound by default. */
	public final KeybindSetting keybind = sgModule.keybind("Keybind").description("Toggles the module.").build();
	/**
	 * Whether the module is on only while {@link #keybind} is held, instead of toggling on each press. Off by default.
	 */
	public final BoolSetting holdMode = sgModule.bool("Hold").description("Only active while the keybind is held.").build();
	/** Whether the module list HUD shows the module while it's on. On by default. */
	public final BoolSetting visibleInList = sgModule.bool("Show In List").description("Show in the module list HUD.").defaultValue(true).build();
	/** Whether toggling the module says so in chat (not for {@link #holdMode} or silent toggles). On by default. */
	public final BoolSetting chatFeedback = sgModule.bool("Chat Feedback").description("Announce toggles in chat.").defaultValue(true).build();

	/**
	 * @param tag         what the module is about (see {@link Tags}): its colour and icon, and {@code #tag} in the
	 *                    launcher. More can be added with {@link #alsoTagged}.
	 * @param name        the display name ("Kill Aura"); its snake_case form ({@code kill_aura}) is the module's id path,
	 *                    so a rename needs the original path or {@link #formerNames} to keep its saved state
	 * @param description one sentence for the menu's tooltip and the launcher
	 */
	protected Module(Tag tag, String name, String description) {
		this(MyriadId.toPath(name), tag, name, description);
	}

	/** Keeps the given snake_case path in profiles and integrations even when the display name changes. */
	@ApiStatus.AvailableSince("2.20.0")
	protected Module(String path, Tag tag, String name, String description) {
		if (path.isEmpty() || !path.equals(MyriadId.toPath(path))) throw new IllegalArgumentException("Invalid module path " + path);
		this.tags = List.of(tag);
		this.name = name;
		this.path = path;
		this.description = description;
	}

	/**
	 * {@code <addon id>:<name in snake_case>}, given when the module is registered.
	 *
	 * @throws IllegalStateException before the module is registered
	 */
	@Override
	public MyriadId id() {
		if (id == null) throw new IllegalStateException("Module '" + name + "' is not registered yet");
		return id;
	}

	/** Called by the module registry with the registering addon's namespace. */
	@ApiStatus.Internal
	public void assignNamespace(String namespace) {
		if (id != null && !id.namespace().equals(namespace)) throw new IllegalStateException("Module '" + name + "' already registered as " + id);
		id = MyriadId.of(namespace, path);
	}

	/** The display name given to the constructor. */
	public String name() {
		return name;
	}

	/** The one-sentence description given to the constructor. */
	public String description() {
		return description;
	}

	/** The module's main tag: the one that gives it its colour and icon. */
	public Tag tag() {
		return tags.getFirst();
	}

	/** Every tag of the module, the main one first. */
	public List<Tag> tags() {
		return tags;
	}

	/** Whether the module has {@code tag}, as its main tag or one added with {@link #alsoTagged}. */
	public boolean hasTag(Tag tag) {
		return tags.contains(tag);
	}

	/** Adds tags besides the main one, for a module about more than one thing (Reach: combat and world). Call it in the constructor. */
	protected final void alsoTagged(Tag... more) {
		List<Tag> all = new ArrayList<>(tags);
		for (Tag t : more) if (!all.contains(t)) all.add(t);
		tags = List.copyOf(all);
	}

	/**
	 * The group the module shows in, in the menu: the one its addon registered it into, or the addon's own window
	 * ({@link ModuleGroup#isAddonWindow()}). Null until it's registered.
	 */
	public @Nullable ModuleGroup group() {
		return group;
	}

	/** Called by the module registry with the group it's registered into. */
	@ApiStatus.Internal
	public void assignGroup(ModuleGroup group) {
		this.group = group;
	}

	/** Whether the module is on right now (false while it's {@linkplain #isSuspended suspended}). */
	public boolean isEnabled() {
		return enabled;
	}

	/** Turns the module on if it's off and off if it's on, as {@link #setEnabled} does. */
	public void toggle() {
		setEnabled(!enabled);
	}

	/** Shortcut for {@code setEnabled(true)}. */
	public void enable() {
		setEnabled(true);
	}

	/** Shortcut for {@code setEnabled(false)}. */
	public void disable() {
		setEnabled(false);
	}

	/**
	 * Turns the module on or off, as the player does, with a line in chat if {@link #chatFeedback} is on. Nothing
	 * happens if it's already that way. Turning it on turns off the modules it {@linkplain #conflictsWith conflicts
	 * with}, subscribes it to the event bus, starts its {@link #whileEnabled} helpers and calls {@link #onEnable}; if
	 * that throws, the module stays off and the player is told why. While it's {@linkplain #isSuspended suspended},
	 * only the player's choice is recorded, and takes effect when the suspension ends.
	 */
	public void setEnabled(boolean enable) {
		setEnabled(enable, true);
	}

	private void setEnabled(boolean enable, boolean feedback) {
		if (profileEnabled != null) {
			profileEnabled = enable;
			return;
		}
		if (!suspenders.isEmpty()) {
			// Held off: the player's choice is kept for when the last suspender lets go.
			if (enable != onAfterSuspension) {
				onAfterSuspension = enable;
				Myriad.config().markDirty();
			}
			if (enable && feedback) info("Suspended by " + suspendedBy() + ": it comes back on when that's done.");
			return;
		}
		switchTo(enable, feedback);
	}

	/** Core's profile loader stages toggle requests during migration until all settings are ready. */
	@ApiStatus.Internal
	public final void stageEnabled(@Nullable Boolean desired) {
		profileEnabled = desired;
	}

	/** Core's staged choice, including changes requested by another module's migration. */
	@ApiStatus.Internal
	public final boolean stagedEnabled() {
		return Boolean.TRUE.equals(profileEnabled);
	}

	private void switchTo(boolean enable, boolean feedback) {
		if (transitioning) {
			// onEnable can reject activation with disable(). Only the outer transition publishes a change.
			if (!enable) abortEnable = true;
			return;
		}
		if (enable == enabled) return;
		transitioning = true;
		try {
			if (enable) {
				if (!activate(feedback)) return;
			} else {
				deactivate(true);
			}
		} finally {
			transitioning = false;
		}
		Myriad.events().post(new ModuleToggleEvent(this, enabled));
		Myriad.config().markDirty();
		if (feedback && chatFeedback.get() && Client.inGame() && !holdMode.get()) {
			// One line per module: toggling it again replaces the line instead of adding another.
			Myriad.chat(Component.literal(name).withStyle(ChatFormatting.WHITE).append(Component.literal(enabled ? " enabled" : " disabled")
				.withStyle(enabled ? ChatFormatting.GREEN : ChatFormatting.RED)), "myriad:toggle:" + id);
		}
	}

	private boolean activate(boolean feedback) {
		abortEnable = false;
		boolean entered = false;
		List<Module> displaced = null;
		try {
			if (!canEnable() || abortEnable) {
				deactivate(false);
				return false;
			}
			for (Class<? extends Module> type : conflicts) {
				Module other = Modules.active(type);
				if (other == null || other == this) continue;
				if (displaced == null) displaced = new ArrayList<>();
				displaced.add(other);
				other.setEnabled(false, feedback);
			}
			Myriad.events().subscribe(this);
			enabled = true;
			guardFailures.set(0);
			while (!abortEnable && startedBindings < bindings.size()) bindings.get(startedBindings++).start.run();
			if (!abortEnable) {
				entered = true;
				onEnable();
			}
			if (!abortEnable) return true;
		} catch (Throwable t) {
			LOG.error("{} failed to enable", id, t);
			cleanup(() -> error("Failed to enable: " + t));
		}
		deactivate(entered);
		if (displaced != null) {
			for (Module other : displaced.reversed()) cleanup(() -> other.setEnabled(true, feedback));
		}
		return false;
	}

	private void deactivate(boolean entered) {
		enabled = false;
		cleanup(() -> Myriad.events().unsubscribe(this));
		cleanup(() -> Myriad.jobs().cancel(this));
		OwnerResources.release(this);
		if (entered) cleanup(this::onDisable);
		while (startedBindings > 0) cleanup(bindings.get(--startedBindings).stop);
		if (overrides != null) {
			List<Setting<?>> owned = overrides;
			overrides = null;
			for (Setting<?> setting : owned) cleanup(() -> setting.release(this));
		}
		cleanup(() -> Modules.resume(this));
	}

	private void cleanup(Runnable action) {
		try {
			action.run();
		} catch (Throwable t) {
			LOG.error("{} failed to clean up", id, t);
		}
	}

	/** Core's record of a temporary setting override to take off on disable. */
	@ApiStatus.Internal
	public final void trackOverride(Setting<?> setting, boolean added) {
		if (added) {
			if (overrides == null) overrides = new ArrayList<>();
			if (!overrides.contains(setting)) overrides.add(setting);
		} else if (overrides != null) overrides.remove(setting);
	}

	/** Called before subscribing or changing conflicting modules. Return false to decline activation. */
	@ApiStatus.AvailableSince("2.20.0")
	protected boolean canEnable() {
		return true;
	}

	/**
	 * Whether something holds the module off ({@link Modules#suspend}) while the player has it on: it comes back on by
	 * itself once the last suspender lets go, and saves as on meanwhile.
	 */
	public boolean isSuspended() {
		return !suspenders.isEmpty() && onAfterSuspension;
	}

	/** Who holds it off, for people ("Search", "Search › Flying the route"), or null when it isn't {@linkplain #isSuspended suspended}. */
	public @Nullable String suspendedBy() {
		if (!isSuspended()) return null;
		StringBuilder s = new StringBuilder();
		for (Object o : suspenders) {
			if (!s.isEmpty()) s.append(", ");
			s.append(o instanceof Module m ? m.name() : o.toString());
		}
		return s.toString();
	}

	/** Whether the profile should save it as on: on, or held off while the player has it on. */
	@ApiStatus.Internal
	public boolean savesEnabled() {
		return suspenders.isEmpty() ? enabled : onAfterSuspension;
	}

	void suspend(Object owner) {
		for (Object o : suspenders) if (o == owner) return;
		if (suspenders.isEmpty()) onAfterSuspension = enabled;
		suspenders.add(owner);
		switchTo(false, false);
	}

	/** Lets go of {@code owner}'s hold; the module comes back on with the last one, if the player has it on. */
	boolean release(Object owner) {
		if (!suspenders.removeIf(o -> o == owner)) return false;
		if (suspenders.isEmpty() && onAfterSuspension) switchTo(true, false);
		return true;
	}

	/**
	 * Runs {@code start} each time the module turns on (right away if it already is), before {@link #onEnable}, and
	 * {@code stop} each time it turns off, after {@link #onDisable}. Helpers that hold resources only while their
	 * module runs bind themselves here, such as {@code ChunkCache} and {@code WorldMesh}. A binding can't be removed,
	 * so make them once (in the constructor or a field initialiser).
	 */
	public void whileEnabled(Runnable start, Runnable stop) {
		bindings.add(new Binding(start, stop));
		if (enabled && startedBindings == bindings.size() - 1) {
			startedBindings++;
			start.run();
		}
	}

	/**
	 * Starts on the first in-game tick while enabled, before jobs run. Stops on leave or disable, whichever
	 * comes first. Both callbacks run on the render thread. Register once during construction.
	 */
	@ApiStatus.AvailableSince("2.20.0")
	public void whileInWorld(Runnable start, Runnable stop) {
		class WorldBinding {
			boolean running;

			@Subscribe(inGame = true, priority = Priority.BEFORE_ACTIONS + 1)
			private void tick(TickEvent.Pre event) {
				if (running || !enabled) return;
				running = true;
				try {
					start.run();
				} catch (RuntimeException | Error failure) {
					disable();
					throw failure;
				}
			}

			@Subscribe
			private void leave(WorldEvent.Leave event) {
				close();
			}

			void close() {
				if (!running) return;
				running = false;
				stop.run();
			}
		}
		WorldBinding binding = new WorldBinding();
		whileEnabled(() -> Myriad.events().subscribe(binding), () -> {
			Myriad.events().unsubscribe(binding);
			binding.close();
		});
	}

	/**
	 * Subscribe a dedicated listener while this module is on and the condition holds. Rechecks only on enable
	 * and when a listed setting changes. Call once during construction, e.g. {@code listenWhile(filter, rain::get, rain)}.
	 */
	@ApiStatus.AvailableSince("2.20.0")
	protected final void listenWhile(Object listener, BooleanSupplier condition, Setting<?>... dependencies) {
		Runnable update = () -> {
			if (enabled && condition.getAsBoolean()) Myriad.events().subscribe(listener);
			else Myriad.events().unsubscribe(listener);
		};
		List<Subscription> watches = new ArrayList<>(dependencies.length);
		whileEnabled(() -> {
			for (Setting<?> setting : dependencies) watches.add(setting.watch(value -> update.run()));
			update.run();
		}, () -> {
			watches.forEach(Subscription::unsubscribe);
			watches.clear();
			Myriad.events().unsubscribe(listener);
		});
	}

	/**
	 * Sets the state without chat feedback, for state that comes from elsewhere rather than from the user: config
	 * being restored, or a {@linkplain #isMirror mirror} following the mod it mirrors.
	 */
	public void setEnabledSilently(boolean enable) {
		setEnabled(enable, false);
	}

	/**
	 * True for a module that mirrors a feature of another mod (a bridge to another client, say): its on/off state,
	 * settings and keybind belong to that mod, which saves them and handles the key. Myriad then neither saves the
	 * module with the profile nor toggles it on its keybind, and only shows and edits it.
	 */
	public boolean isMirror() {
		return false;
	}

	/**
	 * Where the module comes from, in a word or two, shown beside its window's name: in its settings, and in the launcher
	 * when another module has the same name ("Kill Aura · Combat · Meteor"). Null, the default, means its addon's name; a
	 * {@linkplain #isMirror mirror} can name the mod it mirrors instead.
	 */
	@ApiStatus.AvailableSince("2.15.0")
	public @Nullable String source() {
		return null;
	}

	/**
	 * Called when the module turns on, after it's subscribed to the event bus: start what it does. If it throws, the
	 * module is turned off again and the player told. Does nothing by default.
	 */
	protected void onEnable() {
	}

	/**
	 * Called when the module turns off, after it's unsubscribed and core has ended its jobs, breaks, builds and
	 * placements: undo what it changed. An exception is logged and the module stays off. Does nothing by default.
	 */
	protected void onDisable() {
	}

	/**
	 * The version of this module's settings layout. Bump it when you rename, move or change the meaning of settings,
	 * and update older saved settings in {@link #migrateSettings}. Settings that keep their group and name need
	 * nothing: only the ones a user would otherwise lose do. 1 by default.
	 */
	public int settingsVersion() {
		return 1;
	}

	/**
	 * Updates saved settings from {@code fromVersion} to {@code fromVersion + 1}. Called once per version step, in
	 * order, before saved settings written by an older {@link #settingsVersion} load.
	 */
	protected void migrateSettings(int fromVersion, SavedSettings saved) {
		migrateValues(fromVersion, saved);
	}

	/**
	 * Updates the data alone, both for profiles and for shared settings. Only edit {@code saved}. Shared
	 * values come from other players and may be previewed without applying them. Keep effects on other
	 * modules in {@link #migrateSettings}, calling {@code super.migrateSettings} there for this step.
	 */
	@ApiStatus.AvailableSince("2.20.0")
	protected void migrateValues(int fromVersion, SavedSettings saved) {
	}

	/** Migrates a private copy of a shared document, without running profile-only hooks. */
	@ApiStatus.Internal
	public final void upgradeSharedValues(JsonObject values, int version) {
		SavedSettings saved = new SavedSettings(values);
		for (int v = version; v < settingsVersion(); v++) migrateValues(v, saved);
	}

	/**
	 * Modules that can't be on at the same time as this one (two flight modules, Freecam and Free Look): turning this
	 * one on turns them off. Call it from the constructor; the other modules needn't know.
	 */
	@SafeVarargs
	protected final void conflictsWith(Class<? extends Module>... others) {
		conflicts = List.of(others);
	}

	/**
	 * Names (or full ids, {@code "other-addon:old_name"}) this module was saved under before, so a renamed or moved
	 * module keeps its settings, keybind and on/off state. Call it from the constructor.
	 */
	protected final void formerNames(String... names) {
		formerNames = List.of(names);
		aliases = null;
	}

	/** The ids this module was saved under before, from {@link #formerNames}; only once it's registered. */
	public List<MyriadId> formerIds() {
		if (aliases != null) return aliases;
		List<MyriadId> ids = new ArrayList<>(formerNames.size());
		for (String n : formerNames) ids.add(n.indexOf(':') > 0 ? MyriadId.parse(n) : MyriadId.of(id().namespace(), MyriadId.toPath(n)));
		return aliases = List.copyOf(ids);
	}

	/** Brings settings saved at {@code savedVersion} up to {@link #settingsVersion}, step by step. */
	@ApiStatus.Internal
	public void upgradeSavedSettings(JsonObject saved, int savedVersion) {
		SavedSettings view = new SavedSettings(saved);
		for (int v = Math.max(1, savedVersion); v < settingsVersion(); v++) migrateSettings(v, view);
	}

	/**
	 * A view shown at the top of this module's settings window, made each time the window opens: for a module that draws
	 * things, a {@link dev.myriadclient.api.ui.widget.Preview} of what it draws on, so changing a setting shows what it
	 * does. The module draws on it while it's on, through {@link dev.myriadclient.api.event.events.PreviewEvent}, as on
	 * every other preview (the Preview windows a player adds to a workspace). Null (the default) for none.
	 */
	public @Nullable Widget preview() {
		return null;
	}

	/**
	 * Extra text shown next to the module in the module list HUD, e.g. the current mode; null (the default) for none.
	 * Asked often while the list shows, so keep it cheap.
	 */
	public @Nullable String hudInfo() {
		return null;
	}

	/** True when a world and player exist. */
	protected static boolean inGame() {
		return mc.level != null && mc.player != null;
	}

	/** Shows an info notification titled with the module's name. */
	public void info(String message) {
		Myriad.notifications().info(name, message);
	}

	/** Shows a warning notification titled with the module's name. */
	public void warn(String message) {
		Myriad.notifications().warn(name, message);
	}

	/** Shows an error notification titled with the module's name. */
	public void error(String message) {
		Myriad.notifications().error(name, message);
	}

	/** Sends a client-side chat line prefixed with the Myriad tag (see {@link Myriad#chat(Component)}). */
	protected void sendChat(Component text) {
		Myriad.chat(text);
	}

	/** The display name. */
	@Override
	public String toString() {
		return name;
	}

	/** Core's: binds {@link #mc} once the game client exists. */
	@ApiStatus.Internal
	public static void bindClient(Minecraft client) {
		mc = client;
	}
}
