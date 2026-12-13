package dev.myriadclient.gradle;

import net.fabricmc.loom.api.LoomGradleExtensionAPI;
import org.gradle.api.GradleException;
import org.gradle.api.JavaVersion;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.ModuleDependency;
import org.gradle.api.artifacts.dsl.DependencyHandler;
import org.gradle.api.artifacts.dsl.RepositoryHandler;
import org.gradle.api.credentials.PasswordCredentials;
import org.gradle.api.plugins.BasePluginExtension;
import org.gradle.api.plugins.ExtraPropertiesExtension;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.provider.Provider;
import org.gradle.api.publish.PublishingExtension;
import org.gradle.api.publish.maven.MavenPublication;
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository;
import org.gradle.api.tasks.JavaExec;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.SourceSetContainer;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.api.tasks.testing.Test;
import org.gradle.jvm.tasks.Jar;
import org.gradle.jvm.toolchain.JavaLanguageVersion;
import org.gradle.jvm.toolchain.JavaToolchainService;
import org.gradle.jvm.toolchain.JvmVendorSpec;
import org.gradle.language.jvm.tasks.ProcessResources;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Callable;

/**
 * {@code dev.myriadclient.addon}: what every Myriad addon's build has in common, so an addon's build file says only
 * what's its own. It applies Loom and sets up:
 * <ul>
 *   <li>Myriad's maven, for {@code dev.myriadclient} only;</li>
 *   <li>Minecraft, Fabric and Myriad at the versions this plugin's Myriad release was built with, each overridable by
 *   a Gradle property ({@code minecraft_version}, {@code loader_version}, {@code fabric_api_version},
 *   {@code myriad_version}); {@code -PcoreDir=../myriad} builds against core's jar in a checkout instead, and inside
 *   Myriad's own repository (its example addon) the {@code :core} project is used directly;</li>
 *   <li>Essentials on the dev client when {@code essentials_version} is set ({@code -PessentialsDir} for a checkout's,
 *   {@code -PnoEssentials} to leave it out); never on the compile classpath, as players can remove it;</li>
 *   <li>the dev client's switches: {@code -PopenUi}, {@code -Photswap} (and {@code -PdebugPort}),
 *   {@code -PrunDir}, {@code -PquickPlay}, {@code -PquickPlayServer}, {@code -Pusername}, {@code -PscreenshotEvery},
 *   {@code -PauditMixins}, {@code -Papi} and {@code -Psite} (a local config-sharing service and website),
 *   {@code -PupdatesPretend}, with dev checks and the dev console always on;</li>
 *   <li>{@code checkApiOnly} before every compile, and {@code checkApiUsage} after it (no API member marked internal
 *   or deprecated for removal);</li>
 *   <li>Java 25, a sources jar, the LICENSE in the jar, {@code ${version}}, {@code ${myriad_version}} and
 *   {@code ${minecraft_version}} filled in {@code fabric.mod.json}, JUnit 5 for tests;</li>
 *   <li>a maven publication named after {@code archivesName}, and {@code publishAddon}.</li>
 * </ul>
 */
public final class AddonPlugin implements Plugin<Project> {
	static final String MAVEN = "https://maven.myriadclient.dev/releases";
	private static final String JAVA = "25";

	@Override
	public void apply(Project project) {
		project.getPluginManager().apply("net.fabricmc.fabric-loom");
		project.getPluginManager().apply("maven-publish");
		Map<String, String> versions = versions(project);
		repositories(project.getRepositories());
		dependencies(project, versions);
		java(project);
		gametests(project);
		CreateSource.register(project, "createModule", false);
		CreateSource.register(project, "createTest", true);
		devClient(project);
		TaskProvider<CheckApiOnly> checkApiOnly = project.getTasks().register("checkApiOnly", CheckApiOnly.class, t -> {
			t.setGroup("verification");
			t.setDescription("Fails if the addon references Myriad's internals (dev.myriadclient.impl).");
			t.getSources().from(project.fileTree("src/main/java", f -> f.include("**/*.java")));
			t.getProjectDirectory().set(project.getLayout().getProjectDirectory());
		});
		project.getTasks().named("compileJava", t -> t.dependsOn(checkApiOnly));
		// What the compiler linked: no API member marked internal or deprecated for removal (see CheckApiUsage).
		SourceSet main = project.getExtensions().getByType(SourceSetContainer.class).getByName("main");
		TaskProvider<CheckApiUsage> checkApiUsage = project.getTasks().register("checkApiUsage", CheckApiUsage.class, t -> {
			t.setGroup("verification");
			t.setDescription("Fails if the addon uses API members that are core's own or deprecated for removal.");
			t.getClasses().from(main.getOutput().getClassesDirs());
			t.getApiClasspath().from(main.getCompileClasspath());
			t.dependsOn("compileJava");
		});
		project.getTasks().named("classes", t -> t.dependsOn(checkApiUsage));
		publishing(project);
	}

	/**
	 * The versions core was built with, with the project's own properties winning. Each is also set as an extra property
	 * when the project has none, so a build script can still say {@code project.minecraft_version}.
	 */
	private static Map<String, String> versions(Project project) {
		Properties defaults = new Properties();
		try (InputStream in = AddonPlugin.class.getResourceAsStream("versions.properties")) {
			if (in == null) throw new GradleException("The Myriad addon plugin is missing its versions.properties");
			defaults.load(in);
		} catch (IOException e) {
			throw new GradleException("Couldn't read the Myriad addon plugin's versions", e);
		}
		ExtraPropertiesExtension extra = project.getExtensions().getExtraProperties();
		Map<String, String> versions = new HashMap<>();
		for (String name : defaults.stringPropertyNames()) {
			Object own = project.findProperty(name);
			String value = own != null ? own.toString() : defaults.getProperty(name);
			versions.put(name, value);
			if (own == null) extra.set(name, value);
		}
		return versions;
	}

	private static void repositories(RepositoryHandler repositories) {
		repositories.exclusiveContent(exclusive -> exclusive
			.forRepositories(repositories.maven(maven -> {
				maven.setName("Myriad");
				maven.setUrl(MAVEN);
			}))
			.filter(filter -> filter.includeGroup("dev.myriadclient")));
	}

	private static void dependencies(Project project, Map<String, String> versions) {
		DependencyHandler dependencies = project.getDependencies();
		dependencies.add("minecraft", "com.mojang:minecraft:" + versions.get("minecraft_version"));
		dependencies.add("implementation", "net.fabricmc:fabric-loader:" + versions.get("loader_version"));
		dependencies.add("implementation", "net.fabricmc.fabric-api:fabric-api:" + versions.get("fabric_api_version"));

		// While changing core and an addon together: core's jar from a checkout next to this one (`./gradlew :core:jar`
		// there), with no publishing step. Inside Myriad's own repository, the core project itself.
		Object coreDir = project.findProperty("coreDir");
		Project core = coreProject(project);
		if (core != null) {
			dependencies.add("implementation", dependencies.project(Map.of("path", core.getPath())));
			LoomGradleExtensionAPI loom = project.getExtensions().getByType(LoomGradleExtensionAPI.class);
			loom.getMods().create("myriad", mod -> mod.sourceSet("main", core.getPath()));
			loom.getMods().create(project.getName(), mod -> mod.sourceSet("main"));
		} else if (coreDir != null) {
			// The newest jar built there: older versions stay in build/libs after a bump, and javac would take the first.
			Callable<List<File>> newest = () -> project.fileTree(coreDir + "/core/build/libs", t -> {
				t.include("myriad-*.jar");
				t.exclude("*-sources.jar", "*-javadoc.jar");
			}).getFiles().stream().max(Comparator.comparingLong(File::lastModified)).stream().toList();
			dependencies.add("implementation", project.files(newest));
		} else {
			dependencies.add("implementation", "dev.myriadclient:myriad:" + versions.get("myriad_version"));
		}

		// Test-only fixtures are opt-in and versioned with the core the addon compiles against.
		if (project.file("src/test").isDirectory() && (core != null || Boolean.parseBoolean(String.valueOf(project.findProperty("myriadTestKit"))))) {
			dependencies.add("testImplementation", "org.junit.jupiter:junit-jupiter:5.11.4");
			dependencies.add("testRuntimeOnly", "org.junit.platform:junit-platform-launcher:1.11.4");
			if (core != null) {
				dependencies.add("testImplementation", project.files(core.getTasks().named("testKitJar")));
			} else if (coreDir != null) {
				dependencies.add("testImplementation", project.fileTree(coreDir + "/core/build/testkit", t -> t.include("*-testkit.jar")));
			} else {
				dependencies.add("testImplementation", "dev.myriadclient:myriad:" + versions.get("myriad_version") + ":testkit");
			}
		}

		Object essentialsDir = project.findProperty("essentialsDir");
		Object essentials = project.findProperty("essentials_version");
		if (essentialsDir != null) {
			// The newest jar built in that checkout: an older one can still be in build/libs after a version bump.
			Callable<List<File>> newest = () -> project.fileTree(essentialsDir + "/build/libs", t -> {
				t.include("myriad-essentials-*.jar");
				t.exclude("*-sources.jar");
			}).getFiles().stream().max(Comparator.comparingLong(File::lastModified)).stream().toList();
			dependencies.add("localRuntime", project.files(newest));
		} else if (essentials != null && !project.hasProperty("noEssentials")) {
			ModuleDependency dependency = (ModuleDependency) dependencies.add("localRuntime", "dev.myriadclient:myriad-essentials:" + essentials);
			// The core Essentials was released on would load beside this addon's under the same mod id, and Fabric runs
			// whichever it picks.
			dependency.exclude(Map.of("group", "dev.myriadclient", "module", "myriad"));
		}
	}

	/** Myriad's {@code :core} project when the addon is built inside Myriad's own repository (its example addon), else null. */
	private static Project coreProject(Project project) {
		Project core = project.getRootProject().findProject(":core");
		if (core == null || core == project || !core.file("src/main/java/dev/myriadclient/api").isDirectory()) return null;
		return core;
	}

	private static void java(Project project) {
		project.getTasks().withType(JavaCompile.class).configureEach(t -> {
			t.getOptions().getRelease().set(Integer.parseInt(JAVA));
			t.getOptions().setEncoding("UTF-8");
		});
		JavaPluginExtension java = project.getExtensions().getByType(JavaPluginExtension.class);
		java.withSourcesJar();
		java.setSourceCompatibility(JavaVersion.toVersion(JAVA));
		java.setTargetCompatibility(JavaVersion.toVersion(JAVA));

		BasePluginExtension base = project.getExtensions().getByType(BasePluginExtension.class);
		Provider<String> archivesName = base.getArchivesName();
		project.getTasks().named("jar", Jar.class, jar -> jar.from("LICENSE", spec -> spec.rename(name -> name + "_" + archivesName.get())));

		// Read when the file is copied: the build file sets the version after the plugin is applied.
		Provider<String> version = project.provider(() -> project.getVersion().toString());
		Provider<String> myriad = project.provider(() -> String.valueOf(project.findProperty("myriad_version")));
		Provider<String> minecraft = project.provider(() -> String.valueOf(project.findProperty("minecraft_version")));
		// The in-game tests' fabric.mod.json too (see gametests).
		project.getTasks().withType(ProcessResources.class).matching(t -> t.getName().equals("processResources") || t.getName().equals("processGametestResources")).configureEach(t -> {
			t.getInputs().property("version", version);
			t.getInputs().property("myriad_version", myriad);
			t.getInputs().property("minecraft_version", minecraft);
			// Plain text replacement, never Gradle's expand: that runs the file as a Groovy template, and fabric.mod.json is
			// the addon's own file, not its build logic (the Myriad Library's builder hashes the two apart).
			t.filesMatching("fabric.mod.json", file -> file.filter(line -> line.replace("${version}", version.get())
				.replace("${myriad_version}", myriad.get()).replace("${minecraft_version}", minecraft.get())));
		});

		project.getTasks().withType(Test.class).configureEach(Test::useJUnitPlatform);
	}

	private static void devClient(Project project) {
		LoomGradleExtensionAPI loom = project.getExtensions().getByType(LoomGradleExtensionAPI.class);
		loom.getRuns().matching(run -> run.getName().equals("client") || run.getName().equals("testClient")).configureEach(run -> {
			// -PrunDir=run2: another game directory, for a second dev client beside the first. Inside Myriad's repository
			// the repository's own run directory, shared with core's.
			Object runDir = project.findProperty("runDir");
			File base = coreProject(project) != null ? project.getRootDir() : project.getProjectDir();
			run.getRunDirectory().set(new File(base, runDir != null ? runDir.toString() : "run"));
			MapProperty<String, String> properties = run.getSystemProperties();
			// Dev checks: a core service called off the render thread is logged, and .bench measures core's hot paths.
			properties.put("myriad.dev", "true");
			// Opens the Myriad menu over the title screen on launch (handy while working on panels and HUD elements).
			properties.put("myriad.openUi", String.valueOf(project.hasProperty("openUi")));
			// Applies every mixin at startup, so a broken one fails straight away instead of when its class loads.
			properties.put("myriad.auditMixins", String.valueOf(project.hasProperty("auditMixins")));
			// Lines appended to <runDir>/myriad-dev-inbox are run in game (commands, held keys, the menu, screenshots), so
			// tests can be scripted from outside; Essentials' tools/grim-test/client writes there.
			properties.put("myriad.devConsole", "myriad-dev-inbox");
			if (project.hasProperty("screenshotEvery")) properties.put("myriad.screenshotEvery", project.property("screenshotEvery").toString());
			// -Papi=http://localhost:3000 -Psite=...: a local config-sharing service and website instead of Myriad's.
			if (project.hasProperty("api")) properties.put("myriad.api", project.property("api").toString());
			if (project.hasProperty("site")) properties.put("myriad.site", project.property("site").toString());
			// -PlibraryTestRoot=ed25519:...: also trust this root key for the Library's index (dev clients only), to try a
			// local Library signed with test keys.
			if (project.hasProperty("libraryTestRoot")) properties.put("myriad.library.testRoot", project.property("libraryTestRoot").toString());
			// -PupdatesPretend=myriad-essentials=0.0.9: the update check treats those addons as that version.
			if (project.hasProperty("updatesPretend")) properties.put("myriad.updates.pretend", project.property("updatesPretend").toString());
			ListProperty<String> args = run.getProgramArguments();
			if (project.hasProperty("quickPlay")) args.addAll("--quickPlaySingleplayer", project.property("quickPlay").toString());
			// -PquickPlayServer=localhost:25565 -Pusername=GrimTester joins a server as that player (a Grim test server,
			// see Testing in Myriad's docs).
			if (project.hasProperty("quickPlayServer")) args.addAll("--quickPlayMultiplayer", project.property("quickPlayServer").toString());
			if (project.hasProperty("username")) args.addAll("--username", project.property("username").toString());
		});

		// -Photswap: the dev client on the JetBrains Runtime with a debug port, so Essentials' tools/grim-test/reload can
		// swap freshly compiled classes in without a restart (JBR's enhanced redefinition takes added and removed methods
		// and fields too). -PdebugPort=5006 for a second client.
		if (project.hasProperty("hotswap")) {
			JavaToolchainService toolchains = project.getExtensions().getByType(JavaToolchainService.class);
			Object port = project.findProperty("debugPort");
			project.getTasks().withType(JavaExec.class).matching(t -> t.getName().equals("runClient") || t.getName().equals("runTestClient")).configureEach(t -> {
				t.getJavaLauncher().set(toolchains.launcherFor(spec -> {
					spec.getLanguageVersion().set(JavaLanguageVersion.of(JAVA));
					spec.getVendor().set(JvmVendorSpec.JETBRAINS);
				}));
				t.jvmArgs("-XX:+AllowEnhancedClassRedefinition",
					"-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=localhost:" + (port != null ? port : "5005"));
			});
		}
	}

	/**
	 * The addon's in-game tests, when it has {@code src/gametest}: a {@code gametest} source set compiled against the
	 * addon and Myriad Testing, loaded as a mod of its own (its {@code src/gametest/resources/fabric.mod.json} registers
	 * the suites under the {@code myriad-tests} entrypoint) only in the test client, {@code ./gradlew runTestClient}
	 * (the dev client's switches apply). Never part of the addon's jar. Myriad Testing comes from Myriad's maven at
	 * {@code testing_version}, or {@code -PtestingDir=../myriad-testing} for a checkout (its class folders when built,
	 * else its jar).
	 */
	private static void gametests(Project project) {
		if (!project.file("src/gametest").isDirectory()) return;
		SourceSetContainer sets = project.getExtensions().getByType(SourceSetContainer.class);
		SourceSet main = sets.getByName("main");
		SourceSet gametest = sets.create("gametest", s -> {
			s.setCompileClasspath(s.getCompileClasspath().plus(main.getOutput()).plus(main.getCompileClasspath()));
			s.setRuntimeClasspath(s.getRuntimeClasspath().plus(main.getOutput()).plus(main.getRuntimeClasspath()));
		});
		DependencyHandler dependencies = project.getDependencies();
		LoomGradleExtensionAPI loom = project.getExtensions().getByType(LoomGradleExtensionAPI.class);
		Object testingDir = project.findProperty("testingDir");
		File testingClasses = testingDir == null ? null : project.file(testingDir + "/build/classes/java/main");
		File testingResources = testingDir == null ? null : project.file(testingDir + "/build/resources/main");
		if (testingClasses != null && testingClasses.isDirectory() && new File(testingResources, "fabric.mod.json").isFile()) {
			// A checkout's class folders rather than its jar, grouped as the one mod: the command line's hot reload swaps
			// changes to the framework in as it does the addon's, new classes too (`./gradlew classes` there builds them).
			dependencies.add(gametest.getImplementationConfigurationName(), project.files(testingClasses, testingResources));
			loom.getMods().create("myriad-testing", mod -> mod.getModFiles().from(testingClasses, testingResources));
		} else if (testingDir != null) {
			Callable<List<File>> newest = () -> project.fileTree(testingDir + "/build/libs", t -> {
				t.include("myriad-testing-*.jar");
				t.exclude("*-sources.jar");
			}).getFiles().stream().max(Comparator.comparingLong(File::lastModified)).stream().toList();
			dependencies.add(gametest.getImplementationConfigurationName(), project.files(newest));
		} else {
			Object version = project.findProperty("testing_version");
			dependencies.add(gametest.getImplementationConfigurationName(), "dev.myriadclient:myriad-testing:" + (version != null ? version : "0.2.0"));
		}
		// Declaring one mod means declaring them all: the addon itself (unless the in-repository core setup did), then its tests.
		if (loom.getMods().findByName(project.getName()) == null) loom.getMods().create(project.getName(), mod -> mod.sourceSet(main));
		loom.getMods().create(project.getName() + "-tests", mod -> mod.sourceSet(gametest));
		loom.getRuns().create("testClient", run -> {
			run.client();
			run.setConfigName("Test Client");
			run.source(gametest);
		});
		// The test client is the dev client with the tests: whatever the addon sets on its client run (system properties,
		// arguments) goes for it too, once the build script has set them.
		project.afterEvaluate(p -> {
			var client = loom.getRuns().findByName("client");
			var test = loom.getRuns().getByName("testClient");
			if (client == null) return;
			test.getSystemProperties().putAll(client.getSystemProperties());
			for (String arg : client.getVmArgs()) if (!test.getVmArgs().contains(arg)) test.vmArg(arg);
			for (String arg : client.getProgramArgs()) if (!test.getProgramArgs().contains(arg)) test.programArg(arg);
		});
	}

	/**
	 * The addon as {@code <group>:<archivesName>:<version>}, with sources, for addons that build on it (Essentials on
	 * other addons' dev clients, say). {@code publishToMavenLocal} for a local build; {@code publishAddon} builds and
	 * tests it, then publishes to Myriad's maven with the {@code myriadUsername} and {@code myriadPassword} properties.
	 */
	private static void publishing(Project project) {
		PublishingExtension publishing = project.getExtensions().getByType(PublishingExtension.class);
		MavenPublication publication = publishing.getPublications().create("mavenJava", MavenPublication.class,
			p -> p.from(project.getComponents().getByName("java")));
		BasePluginExtension base = project.getExtensions().getByType(BasePluginExtension.class);
		project.afterEvaluate(p -> publication.setArtifactId(base.getArchivesName().get()));
		publishing.getRepositories().maven(maven -> {
			maven.setName("myriad");
			maven.setUrl(MAVEN);
			maven.credentials(PasswordCredentials.class);
		});
		project.getTasks().withType(PublishToMavenRepository.class).configureEach(t -> t.mustRunAfter("build"));
		signing(project);
		project.getTasks().register("publishAddon", t -> {
			t.setGroup("publishing");
			t.setDescription("Builds and tests the addon, then publishes it to Myriad's maven (myriadUsername and myriadPassword).");
			t.dependsOn("build", "publishAllPublicationsToMyriadRepository");
		});
	}

	/** Signing releases for Myriad's updater, and jars that build byte for byte the same from the same source. */
	private static void signing(Project project) {
		// Reproducible archives: the same source gives the same jar, so a build can be checked against another.
		project.getTasks().withType(org.gradle.api.tasks.bundling.AbstractArchiveTask.class).configureEach(t -> {
			t.setPreserveFileTimestamps(false);
			t.setReproducibleFileOrder(true);
		});
		project.getTasks().register("generateSigningKey", GenerateSigningKey.class, t -> {
			t.setGroup("publishing");
			t.setDescription("Makes a key to sign the addon's releases with (prints the public half, writes the private half to ~/.myriad-keys/<project>/).");
			// Outside the project: a clean can't delete it before it's stored, and it can't be committed by mistake.
			// -PsigningKeyDir=<folder> for another place.
			Object dir = project.findProperty("signingKeyDir");
			t.getOutputDir().set(dir != null ? project.file(dir.toString())
				: new File(System.getProperty("user.home"), ".myriad-keys/" + project.getName()));
		});
		project.getTasks().register("libraryInvite", LibraryInvite.class, t -> {
			t.setGroup("publishing");
			t.setDescription("Manages an invite-only Library listing's invites (-Paction=create|list|revoke|revoke-all|grants|revoke-grant|restore-grant|show|listed|dashboard|log), signed with the developer key.");
			t.getAddonId().set(project.provider(() -> {
				Object given = project.findProperty("myriadAddonId");
				if (given != null) return given.toString();
				java.io.File mod = project.file("src/main/resources/fabric.mod.json");
				if (!mod.isFile()) throw new org.gradle.api.GradleException("no src/main/resources/fabric.mod.json: say which addon with -PmyriadAddonId");
				Object id = dev.myriadclient.gradle.signing.Json.object(dev.myriadclient.gradle.signing.Json.parse(java.nio.file.Files.readString(mod.toPath())), "fabric.mod.json").get("id");
				if (!(id instanceof String s)) throw new org.gradle.api.GradleException("fabric.mod.json has no id");
				return s;
			}));
			t.getAction().set(project.provider(() -> (String) project.findProperty("action")));
			t.getKeyFile().set(project.provider(() -> (String) project.findProperty("myriadSigningKeyFile")));
			t.getApi().set(project.provider(() -> (String) project.findProperty("libraryApi")));
			t.getUses().set(project.provider(() -> project.hasProperty("uses") ? Integer.parseInt(project.property("uses").toString()) : null));
			t.getDays().set(project.provider(() -> project.hasProperty("days") ? Integer.parseInt(project.property("days").toString()) : null));
			t.getLabel().set(project.provider(() -> (String) project.findProperty("label")));
			t.getInvite().set(project.provider(() -> project.hasProperty("invite") ? Long.parseLong(project.property("invite").toString()) : null));
			t.getPlayer().set(project.provider(() -> (String) project.findProperty("player")));
			t.getShow().set(project.provider(() -> (String) project.findProperty("show")));
			t.getListed().set(project.provider(() -> (String) project.findProperty("listed")));
			t.getDashboard().set(project.provider(() -> (String) project.findProperty("dashboard")));
		});
		project.getTasks().register("libraryCheck", LibraryCheck.class, t -> {
			t.setGroup("publishing");
			t.setDescription("Runs the Myriad Library's review on the built jar: what would keep it from being listed, and what the maintainer would look at (-PinviteOnly for an invite-only addon).");
			Jar jar = (Jar) project.getTasks().getByName("jar");
			t.dependsOn(jar);
			t.getJar().set(jar.getArchiveFile());
			t.getInviteOnly().set(project.provider(() -> project.hasProperty("inviteOnly")));
		});
		project.getTasks().register("signAddon", SignAddon.class, t -> {
			t.setGroup("publishing");
			t.setDescription("Signs the built jar for Myriad's updater (writes <jar>.sig; key from MYRIAD_SIGNING_KEY).");
			Jar jar = (Jar) project.getTasks().getByName("jar");
			t.dependsOn(jar);
			t.getJar().set(jar.getArchiveFile());
			t.getAllowUndeclaredKey().set(project.provider(() -> project.hasProperty("allowUndeclaredKey")));
			t.getKeyFile().set(project.provider(() -> (String) project.findProperty("myriadSigningKeyFile")));
		});
	}
}
