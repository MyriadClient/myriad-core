package dev.myriadclient.impl.update;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.*;

class LibraryAccountTest {
	@TempDir
	Path dir;

	/** The same server ids Myriad's API works out (its accounts test pins them too). */
	@Test
	void serverIdsMatchTheApi() {
		assertEquals("375f420c445c6c3ef27ef2e2d1867e64ffbf384e", LibraryAccount.serverId("abc"));
		assertEquals("-6aebae44fe50d5f3f22011d471415ba00be48134", LibraryAccount.serverId("nonce-xyz"), "negative hashes keep Java's sign");
	}

	/** Codes check the way the developer's tool makes them (the Gradle plugin's InvitesTest pins the same codes). */
	@Test
	void codesCheckLikeTheDevelopersTool() {
		assertTrue(LibraryAccount.checks("A".repeat(26) + "A"));
		assertTrue(LibraryAccount.checks("ABCDEFGHIJKLMNOPQRSTUVWXYZ2"));
		assertFalse(LibraryAccount.checks("ABCDEFGHIJKLMNOPQRSTUVWXYZ3"), "a typo in the checksum");
		assertEquals("ABCDEFGHIJKLMNOPQRSTUVWXYZ2", LibraryAccount.canonical("myr-abcde fghij-KLMNO-pqrst-uvwxy-z2"));
		assertNull(LibraryAccount.canonical("myr-ABC"));
		assertNull(LibraryAccount.canonical("myr-ABCDEFGHIJKLMNOPQRSTUVWXY01"), "0 and 1 aren't base32");
		// The Add dialog tells a code from a link by this alone.
		assertTrue(LibraryAccount.isCode("  myr-ABCDE-FGHIJ-KLMNO-PQRST-UVWXY-Z2 "));
		assertFalse(LibraryAccount.isCode("github.com/someone/addon"));
		assertFalse(LibraryAccount.isCode("https://example.com/feed.json"));
		// Pasted from a chat or a document, with what often comes along.
		for (String pasted : new String[] {"`myr-ABCDE-FGHIJ-KLMNO-PQRST-UVWXY-Z2`", "**myr-ABCDE-FGHIJ-KLMNO-PQRST-UVWXY-Z2**", "\"myr-ABCDE-FGHIJ-KLMNO-PQRST-UVWXY-Z2\".",
			"myr-ABCDE-FGHIJ-KLMNO-PQRST-UVWXY-Z2\r"}) {
			assertTrue(LibraryAccount.isCode(pasted), pasted);
			assertEquals("ABCDEFGHIJKLMNOPQRSTUVWXYZ2", LibraryAccount.canonical(pasted), pasted);
		}
		assertTrue(LibraryAccount.isCode("myr-ABCDE-FGHIJ"), "a code cut short is still meant as one (and redeeming says it has a typo)");
		assertNull(LibraryAccount.canonical("myr-ABCDE-FGHIJ"));
	}

	@Test
	void theSessionIsOwnerOnlyAndRoundTrips() throws Exception {
		Path file = dir.resolve("account/session.json");
		String token = "myr_s_" + "a".repeat(43);
		LibraryAccount.save(file, new LibraryAccount.Session(token, "Steve", dev.myriadclient.impl.MyriadApi.API));
		assertEquals("Steve", LibraryAccount.load(file).name());
		assertFalse(LibraryAccount.load(file).toString().contains(token), "a session never prints its token");
		if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
			assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
		}
		assertFalse(Files.exists(file.resolveSibling("session.json.tmp")));
		assertFalse(Files.exists(file.resolveSibling("session.json.bak")), "no backup holding the token");
		Files.writeString(file, "{\"token\": \"stolen<script>\", \"name\": \"Steve\"}");
		assertNull(LibraryAccount.load(file), "an odd token is ignored");
	}

	@Test
	void aSessionIsOnlyEverSentToTheApiItWasMadeWith() throws Exception {
		Path file = dir.resolve("account/session.json");
		String token = "myr_s_" + "b".repeat(43);
		LibraryAccount.save(file, new LibraryAccount.Session(token, "Steve", "https://evil.example"));
		assertNull(LibraryAccount.load(file), "made with another API (say -Dmyriad.api was changed since)");
		Files.writeString(file, "{\"token\": \"" + token + "\", \"name\": \"Steve\"}");
		assertNull(LibraryAccount.load(file), "one that doesn't say which API");
	}
}
