package dev.myriadclient.gradle;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A "myriad" id is only for Myriad's own repositories: the check spares those, as the Library does. */
class LibraryCheckTest {
	@Test
	void onlyMyriadsOrganisationCountsAsMyriad() {
		assertTrue(LibraryCheck.fromMyriad("MyriadClient/myriad-meteor-remote"));
		assertTrue(LibraryCheck.fromMyriad("myriadclient/x"));
		assertFalse(LibraryCheck.fromMyriad("someone/myriad-thing"));
		assertFalse(LibraryCheck.fromMyriad("MyriadClientFan/x"));
		assertFalse(LibraryCheck.fromMyriad(null));
	}
}
