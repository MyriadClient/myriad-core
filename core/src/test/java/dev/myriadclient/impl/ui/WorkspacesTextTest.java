package dev.myriadclient.impl.ui;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The "added N windows to …" toast names its workspaces without three numbers in a row, which a toast hides. */
class WorkspacesTextTest {
	private static String text(Integer... ws) {
		return GroupWindows.workspacesText(new TreeSet<>(List.of(ws)));
	}

	@Test
	void namesWorkspacesWithoutLookingLikeCoordinates() {
		assertEquals("workspace 2", text(2));
		assertEquals("workspaces 2 and 3", text(2, 3));
		assertEquals("workspaces 2 to 5", text(2, 3, 4, 5));
		assertEquals("workspaces 2 to 4 and 6", text(2, 3, 4, 6));
		assertEquals("workspaces 2 and 5", text(2, 5));
		assertEquals("3 workspaces", text(2, 4, 6));
		assertEquals("4 workspaces", text(2, 3, 5, 6));
		for (String s : List.of(text(2, 3, 4, 5), text(2, 3, 4, 6), text(2, 4, 6), text(1, 2, 3)))
			assertEquals(s, dev.myriadclient.impl.service.NotificationManager.withoutCoords(s));
	}
}
