package dev.myriadclient.impl.loader;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PrivateStoreTest {
	@TempDir
	Path game;

	private Path dir(String id) {
		return game.resolve("myriad/library/private").resolve(id);
	}

	@Test
	void whatsInstalledIsKeptOutsideModsAndReadBack() throws Exception {
		assertEquals(Map.of(), PrivateStore.installed(game));
		PrivateStore.install(game, "my-addon", "1.2.0", new byte[] {1, 2, 3}, "the lease\n");
		assertEquals(Map.of("my-addon", "1.2.0"), PrivateStore.installed(game));
		assertArrayEquals(new byte[] {1, 2, 3}, PrivateStore.sealed(game, "my-addon", "1.2.0"));
		assertEquals("the lease\n", PrivateStore.lease(game, "my-addon", "1.2.0"));
		assertFalse(Files.exists(game.resolve("mods")), "nothing goes near the mods folder");
		try (var files = Files.list(dir("my-addon"))) {
			assertEquals(3, files.count(), "the sealed jar, its lease, and which version loads: no temporary files left");
		}
	}

	/** Other accounts on the computer shouldn't read a player's addons or leases. */
	@Test
	void everyFileIsOwnerOnly() throws Exception {
		PrivateStore.install(game, "my-addon", "1.2.0", new byte[] {1}, "lease\n");
		PrivateStore.dropLease(game, "my-addon", "1.2.0", "why");
		PrivateStore.setRemoving(game, "my-addon", "My Addon");
		if (!Files.getFileStore(game).supportsFileAttributeView("posix")) return;
		try (var files = Files.list(dir("my-addon"))) {
			for (Path f : files.toList()) assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(f)), f.getFileName().toString());
		}
	}

	/** An update cut short (a crash, a full disk) before it was switched to leaves the old version loading, whole. */
	@Test
	void anUpdateCutShortKeepsTheOldVersion() throws Exception {
		PrivateStore.install(game, "my-addon", "1.2.0", new byte[] {1}, "old lease\n");
		// As far as an update gets before its last step: the new files are there, `current` still names the old one.
		Files.write(dir("my-addon").resolve("1.3.0.sealed"), new byte[] {9});
		Files.writeString(dir("my-addon").resolve("1.3.0.lease.tmp"), "half a lea");
		assertEquals(Map.of("my-addon", "1.2.0"), PrivateStore.installed(game));
		assertArrayEquals(new byte[] {1}, PrivateStore.sealed(game, "my-addon", "1.2.0"));
		assertEquals("old lease\n", PrivateStore.lease(game, "my-addon", "1.2.0"));
		// Finished, the update replaces it and clears the old version and the leftovers out.
		PrivateStore.install(game, "my-addon", "1.3.0", new byte[] {2}, "new lease\n");
		assertEquals(Map.of("my-addon", "1.3.0"), PrivateStore.installed(game));
		assertThrows(IOException.class, () -> PrivateStore.sealed(game, "my-addon", "1.2.0"));
		assertNull(PrivateStore.lease(game, "my-addon", "1.2.0"));
		try (var files = Files.list(dir("my-addon"))) {
			assertEquals(3, files.count());
		}
	}

	/** Ids and versions come from files and the network: none may name a path outside the store. */
	@Test
	void oddIdsAndVersionsNeverBecomePaths() {
		for (String id : new String[] {"..", "../mods", "a/b", "", "A", "my addon", ".hidden"}) {
			assertThrows(IOException.class, () -> PrivateStore.install(game, id, "1.0.0", new byte[1], "l"), id);
			assertThrows(IOException.class, () -> PrivateStore.remove(game, id), id);
			assertNull(PrivateStore.lease(game, id, "1.0.0"), id);
		}
		for (String version : new String[] {"..", ".", "1/2", "../../x", "", "1 0"}) {
			assertThrows(IOException.class, () -> PrivateStore.install(game, "my-addon", version, new byte[1], "l"), version);
			assertThrows(IOException.class, () -> PrivateStore.sealed(game, "my-addon", version), version);
			assertNull(PrivateStore.lease(game, "my-addon", version), version);
		}
		assertFalse(Files.exists(game.resolve("myriad/library/private")), "nothing was written for any of them");
	}

	/** A folder planted in the store (a link to somewhere else, a stray file) isn't taken for an addon. */
	@Test
	void strayEntriesArentAddons() throws Exception {
		Files.createDirectories(dir("real-addon"));
		Files.writeString(dir("real-addon").resolve("current"), "1.0.0\n");
		Files.writeString(game.resolve("myriad/library/private/a-file"), "x");
		Files.createDirectories(dir("no-current"));
		Files.createDirectories(dir("odd-current"));
		Files.writeString(dir("odd-current").resolve("current"), "../../../etc\n");
		Path elsewhere = Files.createDirectories(game.resolve("elsewhere"));
		Files.writeString(elsewhere.resolve("current"), "6.6.6\n");
		try {
			Files.createSymbolicLink(game.resolve("myriad/library/private/linked"), elsewhere);
		} catch (IOException | UnsupportedOperationException e) {
			// No links here; the rest still holds.
		}
		assertEquals(Map.of("real-addon", "1.0.0"), PrivateStore.installed(game));
	}

	@Test
	void aDroppedLeaseLeavesWhyAndANewOneClearsIt() throws Exception {
		PrivateStore.install(game, "my-addon", "1.2.0", new byte[] {1}, "lease\n");
		assertNull(PrivateStore.note(game, "my-addon"));
		PrivateStore.dropLease(game, "my-addon", "1.2.0", "your access to it was taken away");
		assertNull(PrivateStore.lease(game, "my-addon", "1.2.0"));
		assertEquals("your access to it was taken away", PrivateStore.note(game, "my-addon"));
		assertArrayEquals(new byte[] {1}, PrivateStore.sealed(game, "my-addon", "1.2.0"), "the sealed copy stays: with access back, only a lease is needed");
		PrivateStore.putLease(game, "my-addon", "1.2.0", "again\n");
		assertNull(PrivateStore.note(game, "my-addon"));
		assertEquals("again\n", PrivateStore.lease(game, "my-addon", "1.2.0"));
	}

	@Test
	void removingIsMarkedThenDoneAndCanBeTakenBack() throws Exception {
		PrivateStore.install(game, "my-addon", "1.2.0", new byte[] {1}, "lease\n");
		assertNull(PrivateStore.removing(game, "my-addon"));
		PrivateStore.setRemoving(game, "my-addon", "My Addon");
		assertEquals("My Addon", PrivateStore.removing(game, "my-addon"));
		PrivateStore.setRemoving(game, "my-addon", null);
		assertNull(PrivateStore.removing(game, "my-addon"));
		PrivateStore.remove(game, "my-addon");
		assertFalse(Files.exists(dir("my-addon")));
		assertEquals(Map.of(), PrivateStore.installed(game));
		PrivateStore.remove(game, "my-addon");
	}

	/** A huge file put where a lease or version name belongs isn't read into memory. */
	@Test
	void oversizedSmallFilesAreIgnored() throws Exception {
		PrivateStore.install(game, "my-addon", "1.2.0", new byte[] {1}, "lease\n");
		Files.write(dir("my-addon").resolve("1.2.0.lease"), "x".repeat(100_000).getBytes(StandardCharsets.UTF_8));
		assertNull(PrivateStore.lease(game, "my-addon", "1.2.0"));
		Files.write(dir("my-addon").resolve("current"), "1".repeat(100_000).getBytes(StandardCharsets.UTF_8));
		assertEquals(Map.of(), PrivateStore.installed(game));
	}

	/** The latest time seen: a lease from the Library sets it from the API's clock; a start only moves it on, never back. */
	@Test
	void theSeenTimeMovesOnAndALeaseResetsIt() throws Exception {
		LeaseFixture lib = new LeaseFixture();
		byte[] jar = {1, 2, 3};
		Lease lease = lib.lease("my-addon", "1.2.0", jar, LeaseFixture.NOW, LeaseFixture.TOKEN);
		PrivateStore.install(game, "my-addon", "1.2.0", lib.seal(jar, lease), lease.text());
		assertEquals(LeaseFixture.NOW, PrivateStore.seen(game, "my-addon"), "installed: the lease's issue time");
		PrivateStore.saw(game, "my-addon", LeaseFixture.NOW + 500);
		PrivateStore.saw(game, "my-addon", LeaseFixture.NOW + 100);
		assertEquals(LeaseFixture.NOW + 500, PrivateStore.seen(game, "my-addon"), "never back");
		Lease earlier = lib.lease("my-addon", "1.2.0", jar, LeaseFixture.NOW + 50, LeaseFixture.TOKEN);
		PrivateStore.putLease(game, "my-addon", "1.2.0", earlier.text());
		assertEquals(LeaseFixture.NOW + 50, PrivateStore.seen(game, "my-addon"), "a new lease resets it (a clock that was ahead, set right)");
		Files.writeString(dir("my-addon").resolve("seen"), "garbage");
		assertEquals(0, PrivateStore.seen(game, "my-addon"));
	}
}
