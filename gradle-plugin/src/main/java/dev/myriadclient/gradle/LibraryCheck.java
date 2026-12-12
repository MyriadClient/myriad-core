package dev.myriadclient.gradle;

import dev.myriadclient.gradle.signing.Inspect;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.api.tasks.UntrackedTask;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The Myriad Library's review, run on the built jar before a release: what would keep it from being listed (fails the
 * task), and what would send a release to the maintainer for a look (reported, not a failure). An invite-only addon
 * ({@code "access": "invite"} under {@code custom.myriad}, or {@code -PinviteOnly}) is also checked for what can't
 * load from memory.
 */
@UntrackedTask(because = "it reports every time it's asked")
public abstract class LibraryCheck extends DefaultTask {
	/** Ids the Library keeps for Myriad, Minecraft and the mod loaders (the API refuses them too). */
	private static final Pattern RESERVED = Pattern.compile("myriad.*|minecraft|java|fabric.*|fabricloader|quilt.*|forge|neoforge");
	/** What each kind of finding means, in the developer's words. */
	private static final Map<String, String> KINDS = new LinkedHashMap<>();

	static {
		KINDS.put("account", "reads the player's account, the launcher's accounts, or a browser's or Discord's storage");
		KINDS.put("host", "names a web address or server");
		KINDS.put("network", "opens network connections");
		KINDS.put("mixin-network", "has a mixin on Minecraft's networking");
		KINDS.put("process", "starts other programs");
		KINDS.put("reflection", "reaches code by reflection");
		KINDS.put("classloader", "makes its own class loader");
		KINDS.put("unsafe", "uses sun.misc.Unsafe");
		KINDS.put("native-load", "loads native code");
		KINDS.put("native-file", "carries a native library");
		KINDS.put("instrument", "uses Java instrumentation");
		KINDS.put("desktop", "opens files or links on the desktop");
		KINDS.put("jndi", "uses JNDI lookups");
		KINDS.put("deserialization", "deserializes Java objects");
		KINDS.put("myriad-internals", "uses Myriad's internals (checkApiOnly fails the build on this too)");
		KINDS.put("nested", "bundles another jar");
		KINDS.put("multi-release", "is a multi-release jar");
		KINDS.put("hidden-class", "has class files outside the usual places");
		KINDS.put("unreadable-class", "has a class file that can't be read");
		KINDS.put("obfuscated", "looks obfuscated");
	}

	@InputFile
	@PathSensitive(PathSensitivity.NONE)
	public abstract RegularFileProperty getJar();

	@Input
	public abstract Property<Boolean> getInviteOnly();

	@TaskAction
	@SuppressWarnings("unchecked")
	public void check() {
		Map<String, Object> report;
		try {
			report = Inspect.inspect(getJar().get().getAsFile().toPath(), null);
		} catch (IOException e) {
			throw new GradleException("The Library couldn't read this jar: " + e.getMessage(), e);
		}
		String id = String.valueOf(report.get("id"));
		boolean invite = getInviteOnly().get() || "invite".equals(report.get("access"));
		List<String> problems = new ArrayList<>();
		boolean myriad = fromMyriad(report.get("updates")) || report.get("updates") == null && Boolean.TRUE.equals(report.get("myriadSources"));
		if (RESERVED.matcher(id).matches() && !(id.startsWith("myriad") && myriad))
			problems.add("the id " + id + " is kept for Myriad (its own repositories excepted), Minecraft or a mod loader: choose another");
		List<String> keys = report.get("keys") instanceof List<?> l ? (List<String>) l : List.of();
		if (keys.isEmpty()) problems.add("no signing key in fabric.mod.json (custom.myriad.keys): ./gradlew generateSigningKey makes one");
		else if (keys.size() < 2) problems.add("only one key in custom.myriad.keys: the Library also wants a spare, kept offline (./gradlew generateSigningKey again)");
		if (invite && report.get("inviteOnly") instanceof List<?> cant) for (Object c : cant) problems.add("as an invite-only addon: " + c);

		StringBuilder out = new StringBuilder("Myriad Library check of " + id + " " + report.get("version") + (invite ? " (invite-only)" : "") + "\n");
		Map<String, List<String>> review = new LinkedHashMap<>();
		if (report.get("findings") instanceof List<?> findings) {
			for (Object o : findings) {
				if (!(o instanceof Map<?, ?> f) || !(f.get("id") instanceof String fid) || fid.startsWith("unexplained:")) continue;
				String kind = fid.contains(":") ? fid.substring(0, fid.indexOf(':')) : fid;
				String detail = kind.equals("host") ? fid.substring(fid.indexOf(':') + 1) : f.get("where") instanceof List<?> w && !w.isEmpty() ? String.valueOf(w.get(0)) : "";
				review.computeIfAbsent(KINDS.getOrDefault(kind, kind), k -> new ArrayList<>()).add(detail);
			}
		}
		if (review.isEmpty()) out.append("- Nothing that needs the maintainer's look beyond a first listing.\n");
		else {
			out.append("- Looked at by the maintainer (fine when it's what your addon does; once accepted, the same thing in the same class isn't asked about again):\n");
			review.forEach((what, where) -> out.append("    it ").append(what).append(where.stream().anyMatch(s -> !s.isEmpty())
				? ": " + String.join(", ", where.stream().filter(s -> !s.isEmpty()).distinct().limit(5).toList()) + (where.size() > 5 ? ", ..." : "") : "").append('\n'));
		}
		if (!invite && report.get("inviteOnly") instanceof List<?> cant && !cant.isEmpty()) {
			out.append("- Couldn't be invite-only as it is: ").append(String.join("; ", cant.stream().map(String::valueOf).toList())).append('\n');
		}
		if (problems.isEmpty()) out.append("- Ready to list (the release must still be signed and build on a clean machine).");
		else {
			out.append("- Not listable yet:\n");
			problems.forEach(p -> out.append("    ").append(p).append('\n'));
		}
		getLogger().lifecycle(out.toString().stripTrailing());
		if (!problems.isEmpty()) throw new GradleException("The Myriad Library wouldn't list this jar yet (see above).");
	}

	/**
	 * Whether {@code custom.myriad.updates} names a repository of Myriad's own GitHub organisation, where a "myriad" id is
	 * allowed. The Library checks the repository's real owner itself; this only spares Myriad's addons a false refusal.
	 */
	static boolean fromMyriad(Object updates) {
		return updates instanceof String repo && repo.matches("(?i)MyriadClient/[a-z0-9_.-]+");
	}
}
