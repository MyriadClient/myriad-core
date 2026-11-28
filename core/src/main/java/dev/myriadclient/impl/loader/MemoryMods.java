package dev.myriadclient.impl.loader;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.metadata.ModDependency;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.ModContainerImpl;
import net.fabricmc.loader.impl.discovery.ModCandidateImpl;
import net.fabricmc.loader.impl.launch.FabricLauncherBase;
import net.fabricmc.loader.impl.lib.classtweaker.api.ClassTweaker;
import net.fabricmc.loader.impl.lib.classtweaker.api.ClassTweakerReader;
import net.fabricmc.loader.impl.metadata.LoaderModMetadata;
import net.fabricmc.loader.impl.metadata.ModMetadataParser;
import net.fabricmc.loader.impl.metadata.VersionOverrides;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Makes an addon held in memory a Fabric mod like any other: its metadata read by Fabric's own parser, a mod
 * container whose root is the in-memory directory, its classes on the game's class loader. Done while Fabric is
 * still setting its mods up (see {@link MemoryAdapter}), so Fabric itself then reads the addon's entrypoints and
 * mixins, and everything that lists mods (resource packs, Mod Menu, crash reports) finds it.
 *
 * <p>Fabric has no public way to add a mod after it has looked for them, so this reaches into Fabric Loader: the
 * class loader's {@code addUrlFwd}, {@code ModCandidateImpl.createPlain}, and the loader's {@code mods} and
 * {@code modMap}. All of that is here and nowhere else; when a Fabric Loader differs, the addon isn't loaded and
 * says so, and the game starts as usual.
 */
final class MemoryMods {
	static final String UNSUPPORTED = "this Fabric Loader can't load invite-only addons; update Myriad";
	/** Native libraries, versioned ones ({@code libx.so.1}) included. */
	private static final Pattern NATIVE_NAME = Pattern.compile("\\.(so(\\.[0-9]+)*|dll|dylib|jnilib)$");
	private static final Pattern MULTI_RELEASE = Pattern.compile("(?im)^multi-release\\s*:\\s*true\\s*$");

	private MemoryMods() {
	}

	/** The addon's metadata, by Fabric's own reading of its {@code fabric.mod.json}. */
	static LoaderModMetadata metadata(MemoryJar jar, boolean development) throws IOException {
		byte[] json = jar.entries().get("fabric.mod.json");
		if (json == null) throw new IOException("it isn't a Fabric mod");
		try {
			return ModMetadataParser.parseMetadata(new ByteArrayInputStream(json), "invite-only addon " + jar.id(), List.of(), new VersionOverrides(),
				FabricLoaderImpl.INSTANCE.getDependencyOverrides(), development);
		} catch (Exception | LinkageError e) {
			throw new IOException("its fabric.mod.json can't be read");
		}
	}

	/**
	 * Why this addon can't be loaded from memory, or null when it can. An addon loaded this way never went through
	 * Fabric's own checks, so what those would have refused is refused here, along with what only works from a file.
	 *
	 * @param installed the version of a mod that's loaded, by id, or null
	 * @param namespace the names the game runs under ({@link #runtimeNamespace()}), which an access widener must be written in
	 */
	static @Nullable String problem(MemoryJar jar, LoaderModMetadata meta, String id, String version, Function<String, @Nullable Version> installed, String namespace) {
		if (!meta.getId().equals(id) || !meta.getVersion().getFriendlyString().equals(version)) return "it isn't the addon and version it was installed as";
		if (installed.apply(id) != null) return "it's also in your mods folder; remove that file";
		for (String p : meta.getProvides()) if (installed.apply(p) != null) return "it would stand in for " + p + ", which you already have";
		if (!meta.loadsInEnvironment(EnvType.CLIENT)) return "it isn't made for the game client";
		if (!meta.getJars().isEmpty()) return "it bundles other mods, which invite-only addons can't";
		if (!meta.getLanguageAdapterDefinitions().isEmpty()) return "it brings a language adapter, which invite-only addons can't";
		String widener = widenerProblem(jar, meta, namespace);
		if (widener != null) return widener;
		byte[] manifest = jar.entries().get("META-INF/MANIFEST.MF");
		if (manifest != null && MULTI_RELEASE.matcher(new String(manifest, StandardCharsets.UTF_8)).find()) return "it's a multi-release jar, which invite-only addons can't be";
		for (String name : jar.entries().keySet()) {
			String lower = name.toLowerCase(Locale.ROOT);
			if (lower.startsWith("meta-inf/versions/")) return "it's a multi-release jar, which invite-only addons can't be";
			if (NATIVE_NAME.matcher(lower).find()) return "it carries native code, which invite-only addons can't";
		}
		for (ModDependency d : meta.getDependencies()) {
			Version have = installed.apply(d.getModId());
			switch (d.getKind()) {
				case DEPENDS -> {
					if (have == null) return "it needs " + d.getModId() + ", which isn't installed";
					if (!d.matches(have)) return "it needs another version of " + d.getModId() + " than " + have.getFriendlyString();
				}
				case BREAKS -> {
					if (have != null && d.matches(have)) return "it doesn't work with " + d.getModId() + " " + have.getFriendlyString();
				}
				default -> {
					// Recommends, suggests, conflicts: advice, as with any mod.
				}
			}
		}
		return null;
	}

	/**
	 * An access widener (or class tweaker) works from memory: Fabric reads it through the mod's own paths after this
	 * addon is registered, before any game class loads. But Fabric stops the game when one is missing or can't be
	 * read, so it's read here first, exactly as Fabric will, into a reader of its own that changes nothing.
	 */
	private static @Nullable String widenerProblem(MemoryJar jar, LoaderModMetadata meta, String namespace) {
		String file = meta.getClassTweaker();
		if (file == null) return null;
		byte[] text = jar.entries().get(file.startsWith("/") ? file.substring(1) : file);
		if (text == null || !java.nio.file.Files.isRegularFile(jar.root().resolve(file))) return "its access widener (" + file + ") isn't in it";
		try {
			// Fabric reads it strictly as UTF-8 and stops the game over a bad byte; the reader below would let one pass.
			StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(text));
		} catch (CharacterCodingException e) {
			return "its access widener isn't valid UTF-8 text";
		}
		try {
			ClassTweakerReader.create(ClassTweaker.newInstance()).read(text, namespace);
			return null;
		} catch (Exception | LinkageError e) {
			return "its access widener can't be read" + (e.getMessage() == null ? "" : " (" + e.getMessage() + ")");
		}
	}

	/** The names the game's classes go by as it runs: what Fabric reads every mod's access widener in. */
	static String runtimeNamespace() {
		return FabricLauncherBase.getLauncher().getMappingConfiguration().getRuntimeNamespace();
	}

	/** The version of a loaded mod, for {@link #problem}. */
	/**
	 * Why this Fabric Loader can't load invite-only addons, or null. Only loader versions this code was checked with:
	 * a later one could still have the same names but read mods in another order, and the addon would load half.
	 */
	static @Nullable String loaderProblem(@Nullable Version loader) {
		String v = loader == null ? "" : loader.getFriendlyString();
		return v.equals("0.20") || v.startsWith("0.20.") ? null : "this Fabric Loader (" + (v.isEmpty() ? "unknown" : v) + ") hasn't been checked with invite-only addons yet; update Myriad";
	}

	static @Nullable Version installed(FabricLoaderImpl loader, String id) {
		return loader.getModContainer(id).map(c -> c.getMetadata().getVersion()).orElse(null);
	}

	/**
	 * Adds the addon to the game's class loader and to Fabric's mods. Only while Fabric is making its language
	 * adapters: later, Fabric has already read every mod's entrypoints and mixins.
	 */
	@SuppressWarnings("unchecked")
	static void register(FabricLoaderImpl loader, MemoryJar jar, LoaderModMetadata meta) throws IOException {
		try {
			Method createPlain = ModCandidateImpl.class.getDeclaredMethod("createPlain", List.class, LoaderModMetadata.class, boolean.class, Collection.class);
			createPlain.setAccessible(true);
			Field modsField = FabricLoaderImpl.class.getDeclaredField("mods"), mapField = FabricLoaderImpl.class.getDeclaredField("modMap");
			modsField.setAccessible(true);
			mapField.setAccessible(true);
			ClassLoader knot = MemoryMods.class.getClassLoader();
			Method addUrl = knot.getClass().getDeclaredMethod("addUrlFwd", URL.class);
			addUrl.setAccessible(true);
			if (!(modsField.get(loader) instanceof List<?> before) || !(mapField.get(loader) instanceof Map<?, ?> map)) throw new IOException(UNSUPPORTED);

			ModCandidateImpl candidate = (ModCandidateImpl) createPlain.invoke(null, List.of(jar.root()), meta, false, List.of());
			ModContainerImpl container = new ModContainerImpl(candidate);
			if (!container.getRootPaths().equals(List.of(jar.root()))) throw new IOException(UNSUPPORTED);
			// Fabric is going through its list right now (making adapters), so it gets a new list, not a new element.
			List<ModContainerImpl> mods = new ArrayList<>((List<ModContainerImpl>) before);
			mods.add(container);
			Map<String, ModContainerImpl> ids = (Map<String, ModContainerImpl>) map;
			List<String> names = new ArrayList<>(meta.getProvides());
			names.add(0, meta.getId());
			modsField.set(loader, mods);
			names.forEach(n -> ids.put(n, container));
			try {
				// Its classes become loadable last, once it's a mod: never classes on the class path that aren't one.
				addUrl.invoke(knot, jar.url());
			} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
				modsField.set(loader, before);
				names.forEach(ids::remove);
				throw e;
			}
		} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
			throw new IOException(UNSUPPORTED);
		}
	}
}
