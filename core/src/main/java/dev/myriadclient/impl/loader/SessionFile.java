package dev.myriadclient.impl.loader;

import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Reads the saved Myriad session ({@code myriad/account/session.json}) before the game's libraries are up, under the
 * same rules as the account itself: only a session made with the API in use, and only a token that looks like one.
 */
final class SessionFile {
	private static final Pattern TOKEN = Pattern.compile("myr_s_[A-Za-z0-9_-]{43}");

	private SessionFile() {
	}

	/** The session token saved for {@code api}, or null. */
	static @Nullable String token(Path file, String api) {
		try {
			if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 4096) return null;
			Map<String, Object> o = Json.object(Files.readString(file, StandardCharsets.UTF_8));
			if (!api.equals(o.get("api")) || !(o.get("token") instanceof String token)) return null;
			return TOKEN.matcher(token).matches() ? token : null;
		} catch (IOException | RuntimeException e) {
			return null;
		}
	}
}
