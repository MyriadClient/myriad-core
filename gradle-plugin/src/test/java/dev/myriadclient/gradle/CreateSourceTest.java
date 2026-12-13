package dev.myriadclient.gradle;

import org.gradle.api.GradleException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class CreateSourceTest {
	@TempDir Path root;

	@Test
	void createsMatchingFilesAndProtectsEdits() throws IOException {
		String name = "com.example.Waypoints";
		Path file = CreateSource.write(root, name, false);
		assertEquals(root.resolve("com/example/Waypoints.java"), file);
		assertTrue(Files.readString(CreateSource.write(root, name, true)).contains("new Waypoints()"));
		Files.writeString(file, "my code");
		assertThrows(GradleException.class, () -> CreateSource.write(root, name, false));
		assertEquals("my code", Files.readString(file));
	}

	@Test
	void rejectsInvalidNames() {
		for (String name : new String[]{"", "Demo", "com.", "com.class.Demo", "../Demo", "com.example.1Demo"})
			assertThrows(GradleException.class, () -> CreateSource.write(root, name, false));
	}
}
