package dev.myriadclient.impl.loader;

import dev.myriadclient.impl.MyriadApi;
import dev.myriadclient.impl.update.DevKey;
import dev.myriadclient.impl.update.JarEntries;
import dev.myriadclient.impl.update.RootKeys;
import dev.myriadclient.impl.update.SignatureCheck;
import org.junit.jupiter.api.Test;

import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Invite-only addons are loaded while Fabric is still setting its mods up, before the game and its libraries can be
 * used: a class from them touched that early fails to load, or loads before the mixins meant for it. So everything
 * that runs then (this package, and the few update classes it uses) may only use the JDK and Fabric Loader.
 */
class EarlyStageTest {
	private static final List<String> TOO_EARLY = List.of("net/minecraft/", "com/mojang/", "com/google/", "org/slf4j/", "org/apache/", "org/spongepowered/", "it/unimi/",
		"org/lwjgl/", "dev/myriadclient/api/", "dev/myriadclient/mixin/", "net/fabricmc/fabric/");
	/** The classes outside this package the early stage uses, each with its nested classes. */
	private static final List<Class<?>> USED = List.of(DevKey.class, SignatureCheck.class, JarEntries.class, RootKeys.class, MyriadApi.class);

	@Test
	void nothingLoadedThatEarlyTouchesTheGameOrItsLibraries() throws Exception {
		List<Path> classes = new ArrayList<>();
		Path here = dirOf(MemoryAddons.class);
		try (Stream<Path> s = Files.list(here)) {
			s.filter(p -> p.getFileName().toString().endsWith(".class")).forEach(classes::add);
		}
		for (Class<?> c : USED) {
			try (Stream<Path> s = Files.list(dirOf(c))) {
				s.filter(p -> p.getFileName().toString().equals(c.getSimpleName() + ".class") || p.getFileName().toString().startsWith(c.getSimpleName() + "$")).forEach(classes::add);
			}
		}
		assertTrue(classes.size() > 15, "found " + classes.size() + " classes");
		for (Path file : classes) {
			// A class names every class it uses in its constant pool, as text.
			String pool = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
			for (String early : TOO_EARLY) assertFalse(pool.contains(early), file.getFileName() + " uses " + early);
			if (pool.contains("dev/myriadclient/impl/")) {
				for (String ref : references(pool)) {
					boolean known = ref.startsWith("dev/myriadclient/impl/loader/") || USED.stream().anyMatch(c -> ref.equals(c.getName().replace('.', '/')) || ref.startsWith(c.getName().replace('.', '/') + "$"));
					assertTrue(known, file.getFileName() + " uses " + ref + ", which isn't checked for running this early");
				}
			}
		}
	}

	/** The adapter is declared in core's own mod file, so Fabric makes it at the right moment (and has, by now). */
	@Test
	void coreDeclaresTheAdapter() {
		var core = (net.fabricmc.loader.impl.metadata.LoaderModMetadata) net.fabricmc.loader.api.FabricLoader.getInstance().getModContainer("myriad").orElseThrow().getMetadata();
		assertEquals(java.util.Map.of("myriad-memory", MemoryAdapter.class.getName()), core.getLanguageAdapterDefinitions());
		assertTrue(core.getEntrypoints("preLaunch").isEmpty(), "not from a pre-launch entrypoint: that's too late for mixins to be sure");
	}

	private static Path dirOf(Class<?> c) throws URISyntaxException {
		return Path.of(c.getResource(c.getSimpleName() + ".class").toURI()).getParent();
	}

	/** Every {@code dev/myriadclient/impl/...} class name in a class file's constant pool. */
	private static List<String> references(String pool) {
		List<String> out = new ArrayList<>();
		for (int at = pool.indexOf("dev/myriadclient/impl/"); at >= 0; at = pool.indexOf("dev/myriadclient/impl/", at + 1)) {
			int end = at;
			while (end < pool.length() && (Character.isLetterOrDigit(pool.charAt(end)) || pool.charAt(end) == '/' || pool.charAt(end) == '$' || pool.charAt(end) == '_')) end++;
			out.add(pool.substring(at, end));
		}
		return out;
	}
}
