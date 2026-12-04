package dev.myriadclient.gradle.signing;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.time.Duration;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * The hash of an addon repository's build logic: every file that isn't the addon's own code, resources, tests or docs.
 * A Library listing names it, and a new version is signed without a person looking only while it's unchanged, because
 * a build script can make a jar out of anything (even download one), so matching hashes prove nothing unless someone
 * has read how the jar is built. Changed build logic waits for review.
 *
 * <p>The addon's own files (left out): {@code src/main/**} and {@code src/client/**} (except scripts and Gradle files in
 * them), {@code src/test/**}, {@code docs/**}, {@code .github/**}, and at the top level only, Markdown files and the
 * licence ({@code LICENSE}, {@code COPYING} or {@code NOTICE}, plain or {@code .txt}/{@code .md}). Everything else is build
 * logic: the Gradle files, the wrapper, {@code buildSrc}, settings, any script. In {@code gradle.properties} the
 * {@code mod_version} line is ignored, since it changes every release, but only when there's exactly one and neither it
 * nor the line before it continues onto the next (a trailing {@code \}); otherwise the whole file counts.
 *
 * <p>Myriad's own version pins are ignored too, as they follow every Myriad release and only choose which Myriad release
 * builds the addon: in {@code gradle.properties} a {@code myriad_version} or {@code essentials_version} line with a plain
 * version (the addon plugin takes those artifacts only from Myriad's maven), on the same terms as {@code mod_version};
 * and in a {@code build.gradle} or {@code build.gradle.kts}, the one {@code id 'dev.myriadclient.addon' version '...'}
 * line, with a plain version (no interpolation) that Myriad's maven holds, which is the first place a build looks for
 * it. A version that isn't there, two such lines, or anything else about the line, and it counts as written.
 *
 * <p>A symbolic link anywhere refuses the whole repository: it could make a file look like something it isn't.
 * {@code .git} is skipped.
 *
 * <p>The hash is SHA-256 over {@code <path>\0<file sha256 hex>\n} for each build-logic file, sorted by path, paths
 * relative with {@code /}.
 */
public final class BuildHash {
	private static final Pattern PAYLOAD = Pattern.compile(
		"src/(main|client)/.+|src/test/.+|docs/.+|\\.github/.+|[^/]+\\.md|(LICEN[CS]E|COPYING|NOTICE)(\\.(txt|md))?");
	/** Never the addon's own, wherever they are: they run during a build. */
	private static final Pattern SCRIPT = Pattern.compile(".+\\.(gradle|kts|sh|bat|cmd|ps1|py|groovy)");
	private static final Pattern MOD_VERSION = Pattern.compile("\\s*mod_version\\s*[=:].*");
	/** A Myriad version pin with a plain version as its value. */
	private static final Pattern PIN = Pattern.compile("\\s*(myriad_version|essentials_version)\\s*[=:]\\s*[0-9][0-9A-Za-z.+-]{0,63}\\s*");
	/** The addon plugin in a plugins block (Groovy or Kotlin), its version a plain literal: group 3. */
	private static final Pattern PLUGIN = Pattern.compile(
		"\\s*id\\s*(?:\\(\\s*)?(['\"])dev\\.myriadclient\\.addon\\1(?:\\s*\\))?\\s+version\\s*(?:\\(\\s*)?(['\"])([0-9][0-9A-Za-z.-]{0,63})\\2(?:\\s*\\))?\\s*");
	private static final String MAVEN = "https://maven.myriadclient.dev/releases";
	private static final Map<String, Boolean> RELEASED = new ConcurrentHashMap<>();
	public static final int MAX_FILES = 20_000;

	private BuildHash() {
	}

	/** Whether {@code path} (relative, with {@code /}) is the addon's own, not build logic. */
	public static boolean payload(String path) {
		return PAYLOAD.matcher(path).matches() && !SCRIPT.matcher(path).matches();
	}

	/** The build-logic files of {@code repo} and their SHA-256s, sorted by path. */
	public static TreeMap<String, String> files(Path repo) throws IOException {
		return files(repo, BuildHash::released);
	}

	/** {@link #files(Path)}, with {@code released} saying which addon plugin versions Myriad's maven holds. */
	static TreeMap<String, String> files(Path repo, Predicate<String> released) throws IOException {
		Path root = repo.toRealPath();
		TreeMap<String, String> out = new TreeMap<>();
		List<String> problems = new ArrayList<>();
		Files.walkFileTree(root, new SimpleFileVisitor<>() {
			@Override
			public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
				if (dir.equals(root.resolve(".git"))) return FileVisitResult.SKIP_SUBTREE;
				if (Files.isSymbolicLink(dir)) problems.add(rel(root, dir));
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
				String rel = rel(root, file);
				if (attrs.isSymbolicLink() || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
					problems.add(rel);
					return FileVisitResult.CONTINUE;
				}
				if (out.size() >= MAX_FILES) throw new IOException("the repository has too many files");
				if (!payload(rel)) out.put(rel, Signing.hex(Signing.sha256(content(rel, file, released))));
				return FileVisitResult.CONTINUE;
			}
		});
		if (!problems.isEmpty()) throw new IOException("the repository has symbolic links or special files: " + String.join(", ", problems.subList(0, Math.min(5, problems.size()))));
		return out;
	}

	/** The build-logic hash of {@code repo}. */
	public static String of(Path repo) throws IOException {
		return of(repo, BuildHash::released);
	}

	/** {@link #of(Path)}, with {@code released} saying which addon plugin versions Myriad's maven holds. */
	static String of(Path repo, Predicate<String> released) throws IOException {
		StringBuilder s = new StringBuilder();
		for (var e : files(repo, released).entrySet()) s.append(e.getKey()).append('\0').append(e.getValue()).append('\n');
		return HexFormat.of().formatHex(Signing.sha256(s.toString().getBytes(StandardCharsets.UTF_8)));
	}

	private static byte[] content(String rel, Path file, Predicate<String> released) throws IOException {
		byte[] bytes = Files.readAllBytes(file);
		String name = rel.substring(rel.lastIndexOf('/') + 1);
		if (name.equals("build.gradle") || name.equals("build.gradle.kts")) return plugin(bytes, released);
		if (!rel.equals("gradle.properties")) return bytes;
		String[] lines = new String(bytes, StandardCharsets.ISO_8859_1).split("\n", -1);
		int at = only(lines, MOD_VERSION);
		if (at == -2) return bytes; // twice: there's no telling which counts
		boolean[] drop = new boolean[lines.length];
		if (at >= 0 && !continued(lines, at)) drop[at] = true;
		else if (at >= 0) return bytes;
		for (String key : new String[]{"myriad_version", "essentials_version"}) {
			Pattern k = Pattern.compile("\\s*" + key + "\\s*[=:].*");
			int pin = only(lines, k);
			// Only a lone, plain one, neither continued nor continuing the line before: otherwise it stays, as written.
			if (pin >= 0 && PIN.matcher(lines[pin]).matches() && !continued(lines, pin)) drop[pin] = true;
		}
		StringBuilder kept = new StringBuilder();
		for (int i = 0; i < lines.length; i++) if (!drop[i]) kept.append(lines[i]).append('\n');
		// Unchanged from before for a file with no pins (only mod_version's line dropped, as it always was).
		return at < 0 && !anyDropped(drop) ? bytes : kept.toString().getBytes(StandardCharsets.ISO_8859_1);
	}

	/** The one line matching {@code p}: its index, -1 for none, -2 for more than one. */
	private static int only(String[] lines, Pattern p) {
		int at = -1;
		for (int i = 0; i < lines.length; i++) {
			if (!p.matcher(lines[i]).matches()) continue;
			if (at >= 0) return -2;
			at = i;
		}
		return at;
	}

	/** Whether line {@code i} continues onto the next, or the line before continues onto it. */
	private static boolean continued(String[] lines, int i) {
		return continues(lines[i]) || (i > 0 && continues(lines[i - 1]));
	}

	private static boolean anyDropped(boolean[] drop) {
		for (boolean d : drop) if (d) return true;
		return false;
	}

	/** A build script with its one addon-plugin line's version taken out, when Myriad's maven holds that version. */
	private static byte[] plugin(byte[] bytes, Predicate<String> released) {
		String[] lines = new String(bytes, StandardCharsets.UTF_8).split("\n", -1);
		int at = -1;
		for (int i = 0; i < lines.length; i++) {
			if (!lines[i].contains("dev.myriadclient.addon")) continue;
			if (at >= 0 || !PLUGIN.matcher(lines[i]).matches()) return bytes; // a second mention, or not the plain form
			at = i;
		}
		if (at < 0) return bytes;
		var m = PLUGIN.matcher(lines[at]);
		if (!m.matches() || !released.test(m.group(3))) return bytes;
		lines[at] = "id 'dev.myriadclient.addon' version (a Myriad release)";
		return String.join("\n", lines).getBytes(StandardCharsets.UTF_8);
	}

	/** Whether Myriad's maven holds the addon plugin at {@code version} (its plugin marker's pom). Asked once a version. */
	static boolean released(String version) {
		return RELEASED.computeIfAbsent(version, v -> {
			String marker = MAVEN + "/dev/myriadclient/addon/dev.myriadclient.addon.gradle.plugin/" + v + "/dev.myriadclient.addon.gradle.plugin-" + v + ".pom";
			try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build()) {
				HttpRequest req = HttpRequest.newBuilder(URI.create(marker)).timeout(Duration.ofSeconds(15)).method("HEAD", HttpRequest.BodyPublishers.noBody()).build();
				return http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode() == 200;
			} catch (IOException | InterruptedException | RuntimeException e) {
				if (e instanceof InterruptedException) Thread.currentThread().interrupt();
				return false;
			}
		});
	}

	/** Whether a properties line goes on onto the next one (it ends in a backslash). */
	private static boolean continues(String line) {
		return line.stripTrailing().endsWith("\\");
	}

	private static String rel(Path root, Path p) {
		return root.relativize(p).toString().replace('\\', '/');
	}
}
