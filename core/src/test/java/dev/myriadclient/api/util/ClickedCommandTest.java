package dev.myriadclient.api.util;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Clicked text runs a Myriad command only when Myriad made the link this run: never a server's or a book's. */
class ClickedCommandTest {
	private static String secret() throws ReflectiveOperationException {
		Field f = Texts.class.getDeclaredField("CLICK_SECRET");
		f.setAccessible(true);
		return (String) f.get(null);
	}

	@Test
	void onlyLinksCarryingThisRunsSecretRun() throws ReflectiveOperationException {
		String secret = secret();
		assertEquals(32, secret.length(), "16 random bytes");
		assertEquals(".update add yes", Texts.clickedCommand("#myriad:" + secret + " .update add yes"));
		assertNull(Texts.clickedCommand(".update add yes"), "a server's plain command");
		assertNull(Texts.clickedCommand("#myriad:" + "0".repeat(32) + " .update add yes"), "a guessed or old secret");
		assertNull(Texts.clickedCommand("#myriad:" + secret + ".update add yes"), "the secret must be followed by a space");
		assertTrue(Texts.looksLikeMyriadClick("#myriad:abc .x"));
		assertFalse(Texts.looksLikeMyriadClick("/give @s diamond"));
	}
}
