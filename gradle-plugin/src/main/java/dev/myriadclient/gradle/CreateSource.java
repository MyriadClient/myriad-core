package dev.myriadclient.gradle;

import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

import javax.lang.model.SourceVersion;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Writes starter code once. The addon author owns the file from then on. */
@DisableCachingByDefault(because = "Creates user-editable source files")
public abstract class CreateSource extends DefaultTask {
	@Input public abstract Property<String> getModuleName();
	@Input public abstract Property<Boolean> getTestSource();
	@Internal public abstract DirectoryProperty getSourceRoot();

	static void register(Project project, String task, boolean test) {
		project.getTasks().register(task, CreateSource.class, t -> {
			t.setGroup("myriad");
			t.setDescription("Creates a " + (test ? "JUnit test" : "module") + " for -Pmodule=com.example.Waypoints.");
			t.getModuleName().set(project.getProviders().gradleProperty("module").orElse(""));
			t.getTestSource().set(test);
			t.getSourceRoot().set(project.getLayout().getProjectDirectory().dir(test ? "src/test/java" : "src/main/java"));
		});
	}

	@TaskAction
	public void create() throws IOException {
		String name = getModuleName().get();
		boolean test = getTestSource().get();
		Path file = write(getSourceRoot().get().getAsFile().toPath(), name, test);
		getLogger().lifecycle("Created {}. {}", file, test ? "Set myriadTestKit=true in gradle.properties and run ./gradlew test."
			: "Register new " + name + "() in your addon entry point.");
	}

	static Path write(Path root, String name, boolean test) throws IOException {
		int dot = name.lastIndexOf('.');
		if (dot < 1 || !SourceVersion.isName(name) || !Character.isUpperCase(name.codePointAt(dot + 1)))
			throw new GradleException("Supply a fully qualified module class, e.g. -Pmodule=com.example.Waypoints");
		String pkg = name.substring(0, dot);
		String type = name.substring(dot + 1);
		Path file = root.resolve(name.replace('.', '/') + (test ? "Test.java" : ".java"));
		Files.createDirectories(file.getParent());
		try {
			return Files.writeString(file, (test ? TEST : MODULE).formatted(pkg, type), StandardOpenOption.CREATE_NEW);
		} catch (FileAlreadyExistsException e) {
			throw new GradleException("Refusing to overwrite " + file);
		}
	}

	private static final String MODULE = """
		package %1$s;

		import dev.myriadclient.api.module.Module;
		import dev.myriadclient.api.module.Tags;

		public final class %2$s extends Module {
			public %2$s() {
				super(Tags.MISC, "%2$s", "");
			}
		}
		""";

	private static final String TEST = """
		package %1$s;

		import dev.myriadclient.testkit.MyriadTest;
		import org.junit.jupiter.api.Test;

		import static org.junit.jupiter.api.Assertions.assertTrue;

		class %2$sTest {
			@Test
			void releasesResourcesOnDisable() {
				try (var client = MyriadTest.create()) {
					var module = client.register(new %2$s());
					module.enable();
					assertTrue(module.isEnabled());
					client.tick();
					module.disable();
					client.assertReleased(module);
				}
			}
		}
		""";
}
