package dev.myriadclient.impl.loader;

import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.impl.metadata.LoaderModMetadata;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * An addon loaded from memory never went through Fabric's own resolving, so what Fabric would have refused (or what
 * can't work without a file) has to be refused here, with a reason, before anything is added to the game.
 */
class MemoryRulesTest {
	private static final Map<String, String> INSTALLED = Map.of("minecraft", "26.3", "myriad", "2.12.0", "fabricloader", "0.20.1", "java", "25", "sodium", "0.9.2");
	private static final Function<String, @Nullable Version> HAVE = id -> {
		try {
			return INSTALLED.containsKey(id) ? Version.parse(INSTALLED.get(id)) : null;
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	};

	/** The names this game runs under, as Fabric will read wideners in. */
	private static final String NS = MemoryMods.runtimeNamespace();

	private static @Nullable String problem(String extraJson, Map<String, String> extraEntries) throws IOException {
		Map<String, String> e = new LinkedHashMap<>();
		e.put("fabric.mod.json", LeaseFixture.modJson("my-addon", "1.2.0", extraJson));
		e.put("com/example/Addon.class", "x");
		e.putAll(extraEntries);
		MemoryJar jar = MemoryJar.of("my-addon", LeaseFixture.jar(e));
		LoaderModMetadata meta = MemoryMods.metadata(jar, false);
		return MemoryMods.problem(jar, meta, "my-addon", "1.2.0", HAVE, NS);
	}

	private static void refused(String what, String extraJson, Map<String, String> extraEntries) throws IOException {
		String why = problem(extraJson, extraEntries);
		assertNotNull(why, what);
		assertTrue(why.contains(what), why);
	}

	@Test
	void aPlainAddonLoads() throws IOException {
		assertNull(problem("", Map.of()));
		assertNull(problem("\"mixins\": [\"my-addon.mixins.json\"], \"icon\": \"assets/my-addon/icon.png\", \"depends\": {\"myriad\": \">=2.10.0\", \"minecraft\": \"~26.3\", \"java\": \">=25\"}, "
			+ "\"breaks\": {\"sodium\": \"<0.9.0\"}, \"suggests\": {\"not-here\": \"*\"}, \"custom\": {\"myriad\": {\"keys\": []}}, ", Map.of("my-addon.mixins.json", "{}")));
	}

	/** Fabric only unpacks bundled jars while it looks for mods; from memory they'd silently be missing. */
	@Test
	void bundledModsAreRefused() throws IOException {
		refused("bundles other mods", "\"jars\": [{\"file\": \"META-INF/jars/lib.jar\"}], ", Map.of("META-INF/jars/lib.jar", "x"));
	}

	@Test
	void itsOwnLanguageAdapterIsRefused() throws IOException {
		refused("language adapter", "\"languageAdapters\": {\"mine\": \"com.example.Adapter\"}, ", Map.of());
	}

	/** Access wideners are how addons reach the game's internals: one works from memory like from a file. */
	@Test
	void anAccessWidenerIsFine() throws IOException {
		String widener = "accessWidener v2 " + NS + "\naccessible field net/minecraft/client/Minecraft rightClickDelay I\n";
		assertNull(problem("\"accessWidener\": \"my-addon.accesswidener\", ", Map.of("my-addon.accesswidener", widener)));
		assertNull(problem("\"accessWidener\": \"data/deep/my-addon.accesswidener\", ", Map.of("data/deep/my-addon.accesswidener", widener)));
	}

	/**
	 * Fabric stops the whole game over an access widener it can't find or read. From memory that would be one addon
	 * breaking every start, so a bad one is caught here first and only that addon is left out.
	 */
	@Test
	void aMissingOrBrokenAccessWidenerIsRefusedBeforeFabricSeesIt() throws IOException {
		refused("isn't in it", "\"accessWidener\": \"my-addon.accesswidener\", ", Map.of());
		refused("isn't in it", "\"accessWidener\": \"assets\", ", Map.of("assets/a.txt", "x"));
		refused("can't be read", "\"accessWidener\": \"my-addon.accesswidener\", ", Map.of("my-addon.accesswidener", "not an access widener\n"));
		refused("can't be read", "\"accessWidener\": \"my-addon.accesswidener\", ", Map.of("my-addon.accesswidener", "accessWidener v2 " + NS + "\nbogus line here\n"));
		refused("can't be read", "\"accessWidener\": \"my-addon.accesswidener\", ", Map.of("my-addon.accesswidener", "accessWidener v2 some-other-names\n"));
		refused("can't be read", "\"accessWidener\": \"my-addon.accesswidener\", ", Map.of("my-addon.accesswidener", ""));
	}

	/** Native libraries are loaded by file path: there is none. */
	@Test
	void nativeCodeIsRefused() throws IOException {
		for (String name : new String[] {"natives/libthing.so", "thing.DLL", "lib/thing.dylib", "x.jnilib", "natives/libthing.so.1", "libthing.so.1.2"}) refused("native code", "", Map.of(name, "x"));
		assertNull(problem("", Map.of("assets/my-addon/lang/so.json", "{}", "data/thing.solid", "x")), "only native libraries' names");
	}

	@Test
	void multiReleaseJarsAreRefused() throws IOException {
		refused("multi-release", "", Map.of("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nMulti-Release: true\n"));
		refused("multi-release", "", Map.of("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nmulti-release:TRUE\r\n"));
		assertNull(problem("", Map.of("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nMulti-Release: false\n")));
		refused("multi-release", "", Map.of("META-INF/versions/25/com/example/Addon.class", "x"));
	}

	/** Fabric stops the game over one bad byte in an access widener (it reads strictly as UTF-8): caught here first. */
	@Test
	void anAccessWidenerThatIsntUtf8IsRefused() throws IOException {
		byte[] bad = ("accessWidener v2 " + NS + "\naccessible field net/minecraft/client/Minecraft rightClickDelay I # caf\u00e9\n").getBytes(StandardCharsets.ISO_8859_1);
		java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
		try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(out)) {
			for (Map.Entry<String, byte[]> e : Map.of("fabric.mod.json", LeaseFixture.modJson("my-addon", "1.2.0", "\"accessWidener\": \"my-addon.accesswidener\", ").getBytes(StandardCharsets.UTF_8),
				"my-addon.accesswidener", bad).entrySet()) {
				zip.putNextEntry(new java.util.zip.ZipEntry(e.getKey()));
				zip.write(e.getValue());
				zip.closeEntry();
			}
		}
		MemoryJar jar = MemoryJar.of("my-addon", out.toByteArray());
		String why = MemoryMods.problem(jar, MemoryMods.metadata(jar, false), "my-addon", "1.2.0", HAVE, NS);
		assertNotNull(why);
		assertTrue(why.contains("UTF-8"), why);
	}

	/** Only Fabric Loader versions the registration was checked with: a later one could read mods in another order. */
	@Test
	void onlyACheckedFabricLoaderLoadsThem() throws Exception {
		assertNull(MemoryMods.loaderProblem(net.fabricmc.loader.api.Version.parse("0.20.1")));
		assertNull(MemoryMods.loaderProblem(net.fabricmc.loader.api.Version.parse("0.20.9")));
		for (String v : new String[] {"0.21.0", "0.19.2", "1.0.0", "0.200.0"}) {
			String why = MemoryMods.loaderProblem(net.fabricmc.loader.api.Version.parse(v));
			assertNotNull(why, v);
			assertTrue(why.contains("update Myriad"), why);
		}
		assertNotNull(MemoryMods.loaderProblem(null));
	}

	/** Fabric's resolver never saw this addon's needs: an unmet one is said here, not found out by a crash. */
	@Test
	void unmetNeedsAreRefused() throws IOException {
		refused("needs not-here", "\"depends\": {\"not-here\": \"*\"}, ", Map.of());
		refused("another version of myriad", "\"depends\": {\"myriad\": \">=3.0.0\"}, ", Map.of());
		refused("another version of minecraft", "\"depends\": {\"minecraft\": \"~26.4\"}, ", Map.of());
		refused("doesn't work with sodium", "\"breaks\": {\"sodium\": \"*\"}, ", Map.of());
	}

	/** The same addon as a file in mods and from memory would be two mods with one id. */
	@Test
	void anIdAlreadyLoadedIsRefused() throws IOException {
		Map<String, String> e = Map.of("fabric.mod.json", LeaseFixture.modJson("sodium", "1.0.0", ""));
		MemoryJar jar = MemoryJar.of("sodium", LeaseFixture.jar(e));
		assertTrue(MemoryMods.problem(jar, MemoryMods.metadata(jar, false), "sodium", "1.0.0", HAVE, NS).contains("also in your mods folder"));
		refused("stand in for sodium", "\"provides\": [\"sodium\"], ", Map.of());
	}

	/** What's inside must be the addon and version the lease and the store named. */
	@Test
	void theJarMustBeWhatItWasInstalledAs() throws IOException {
		Map<String, String> e = Map.of("fabric.mod.json", LeaseFixture.modJson("my-addon", "1.2.0", ""));
		MemoryJar jar = MemoryJar.of("my-addon", LeaseFixture.jar(e));
		LoaderModMetadata meta = MemoryMods.metadata(jar, false);
		assertNotNull(MemoryMods.problem(jar, meta, "other-addon", "1.2.0", HAVE, NS));
		assertNotNull(MemoryMods.problem(jar, meta, "my-addon", "1.2.1", HAVE, NS));
		assertNull(MemoryMods.problem(jar, meta, "my-addon", "1.2.0", HAVE, NS));
	}

	@Test
	void aServerOnlyModIsRefused() throws IOException {
		Map<String, String> e = Map.of("fabric.mod.json", LeaseFixture.modJson("my-addon", "1.2.0", "").replace("\"client\"", "\"server\""));
		MemoryJar jar = MemoryJar.of("my-addon", LeaseFixture.jar(e));
		assertTrue(MemoryMods.problem(jar, MemoryMods.metadata(jar, false), "my-addon", "1.2.0", HAVE, NS).contains("game client"));
	}

	@Test
	void aJarThatIsntAModIsRefused() throws IOException {
		assertThrows(IOException.class, () -> MemoryMods.metadata(MemoryJar.of("my-addon", LeaseFixture.jar(Map.of("a.txt", "x"))), false));
		assertThrows(IOException.class, () -> MemoryMods.metadata(MemoryJar.of("my-addon", LeaseFixture.jar(Map.of("fabric.mod.json", "{not json"))), false));
		assertThrows(IOException.class, () -> MemoryMods.metadata(MemoryJar.of("my-addon", LeaseFixture.jar(Map.of("fabric.mod.json", "{\"schemaVersion\": 1}"))), false));
	}
}
