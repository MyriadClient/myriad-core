package dev.myriadclient.impl.loader;

import org.junit.jupiter.api.Test;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.ReadOnlyFileSystemException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class MemoryJarTest {
	private static MemoryJar jar() throws IOException {
		Map<String, String> e = new LinkedHashMap<>();
		e.put("fabric.mod.json", "{}");
		e.put("META-INF/", "");
		e.put("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n");
		e.put("com/example/Addon.class", "class bytes");
		e.put("assets/my-addon/icon.png", "png");
		e.put("assets/my-addon/empty.txt", "");
		e.put("assets/my-addon/lang/en_us.json", "{\"a\": \"b\"}");
		e.put("assets/my-addon/odd name+plus %41 é.txt", "odd");
		return MemoryJar.of("my-addon", LeaseFixture.jar(e));
	}

	private static String read(URL url) throws IOException {
		try (InputStream in = url.openStream()) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	/** The class loader reads classes and resources through the jar's own address, straight from memory. */
	@Test
	void aClassLoaderReadsItsEntries() throws Exception {
		MemoryJar jar = jar();
		try (URLClassLoader loader = new URLClassLoader(new URL[] {jar.url()}, null)) {
			assertEquals("class bytes", read(loader.getResource("com/example/Addon.class")));
			assertEquals("png", read(loader.findResource("assets/my-addon/icon.png")));
			assertEquals("", read(loader.getResource("assets/my-addon/empty.txt")), "an empty file is a file");
			assertEquals("odd", read(loader.getResource("assets/my-addon/odd name+plus %41 é.txt")), "names are taken as they are: + is a plus, %41 isn't an A");
			assertNull(loader.getResource("com/example/Missing.class"));
			assertNull(loader.getResource("assets/my-addon/odd name plus A é.txt"));
			assertNull(loader.getResource("../other-addon/secret"));
			assertNull(loader.getResource("META-INF"), "a directory isn't a resource");
		}
	}

	/** Nothing about the address touches the network or the disk: it has no host, and no file behind it. */
	@Test
	void theAddressIsItsOwn() throws Exception {
		URL a = jar().url(), b = jar().url();
		assertEquals("myriad-addon", a.getProtocol());
		assertEquals("", a.getHost());
		assertEquals(a, b);
		assertEquals(a.hashCode(), b.hashCode());
		assertNotEquals(a, MemoryJar.of("other-addon", LeaseFixture.jar(Map.of("a", "b"))).url());
		assertThrows(FileNotFoundException.class, () -> new URL(a, "nope").openStream());
		assertThrows(FileNotFoundException.class, () -> new URL(a, "/other-addon/fabric.mod.json").openStream(), "one addon's address serves only its own entries");
		assertThrows(Exception.class, () -> Path.of(a.toURI()), "and it is no file anywhere");
	}

	/** Fabric, resource packs and icons read a mod through paths: the same entries, as a read-only directory. */
	@Test
	void theEntriesAreAReadOnlyDirectory() throws Exception {
		Path root = jar().root();
		assertTrue(Files.isDirectory(root));
		assertTrue(Files.isDirectory(root.resolve("assets/my-addon")));
		assertTrue(Files.isRegularFile(root.resolve("fabric.mod.json")));
		assertFalse(Files.exists(root.resolve("nope.txt")));
		assertEquals("png", Files.readString(root.resolve("assets").resolve("my-addon").resolve("icon.png")));
		assertEquals(3, Files.size(root.resolve("assets/my-addon/icon.png")));
		assertEquals("{\"a\": \"b\"}", new String(Files.newInputStream(root.resolve("assets/my-addon/lang/en_us.json")).readAllBytes(), StandardCharsets.UTF_8));
		try (Stream<Path> list = Files.list(root)) {
			assertEquals(List.of("/META-INF", "/assets", "/com", "/fabric.mod.json"), list.map(Path::toString).sorted().toList());
		}
		try (Stream<Path> walk = Files.walk(root.resolve("assets"))) {
			assertEquals(4, walk.filter(Files::isRegularFile).count());
		}
		Path icon = root.resolve("assets/my-addon/icon.png");
		assertEquals("my-addon/icon.png", root.resolve("assets").relativize(icon).toString());
		assertEquals("icon.png", icon.getFileName().toString());
		assertEquals(root.resolve("assets/my-addon"), icon.getParent());
		assertEquals(icon, root.resolve("assets/other/../my-addon/./icon.png").normalize());
		assertEquals(icon, icon.toRealPath());
		assertTrue(icon.startsWith(root.resolve("assets")));
		assertEquals("/", root.getFileSystem().getSeparator());
		assertTrue(root.getFileSystem().isOpen());

		assertThrows(NoSuchFileException.class, () -> Files.readAllBytes(root.resolve("nope.txt")));
		assertThrows(NoSuchFileException.class, () -> Files.readAllBytes(root.resolve("../../etc/passwd")), "nothing above the root");
		assertThrows(ReadOnlyFileSystemException.class, () -> Files.writeString(icon, "x"));
		assertThrows(ReadOnlyFileSystemException.class, () -> Files.delete(icon));
		assertThrows(ReadOnlyFileSystemException.class, () -> Files.createDirectory(root.resolve("new")));
	}

	/** Code that assumes a mod is a file fails cleanly, rather than finding some file by accident. */
	@Test
	void itIsNeverAFileOnDisk() throws Exception {
		Path icon = jar().root().resolve("assets/my-addon/icon.png");
		assertThrows(UnsupportedOperationException.class, icon::toFile);
		assertEquals(MemoryFs.SCHEME, icon.toUri().getScheme());
		assertThrows(Exception.class, () -> Path.of(icon.toUri()), "its address can't be turned back into a path by anyone else");
		assertNotEquals(FileSystems.getDefault(), icon.getFileSystem());
		assertThrows(Exception.class, () -> FileSystems.getDefault().getPath("/").resolve(icon), "nor mixed with real paths");
	}

	/** The jar is read as strictly as any jar Myriad checks, and can't unpack without limit. */
	@Test
	void oddJarsAreRefused() {
		assertThrows(IOException.class, () -> MemoryJar.of("my-addon", new byte[100]));
		assertThrows(IOException.class, () -> MemoryJar.of("my-addon", "not a zip at all, just some text that's long enough".getBytes(StandardCharsets.UTF_8)));
		Map<String, String> many = new LinkedHashMap<>();
		for (int i = 0; i <= MemoryJar.MAX_ENTRIES; i++) many.put("f" + i, "");
		assertThrows(IOException.class, () -> MemoryJar.of("my-addon", LeaseFixture.jar(many)));
	}
}
