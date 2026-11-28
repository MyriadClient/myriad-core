package dev.myriadclient.impl.loader;

import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Where invite-only addons are kept: {@code myriad/library/private/<id>/}, never the mods folder. Each holds
 * {@code <version>.sealed} (the jar, encrypted for this player), {@code <version>.lease} (what opens it, for a while)
 * and {@code current} (which version loads). A new version is written whole before {@code current} names it, so an
 * update cut short leaves the old one loading. {@code note} says why there's no lease, when the Library said why;
 * {@code remove} marks an addon the player removed, cleared out at the next start. {@code seen} is the latest time
 * Myriad has seen for the addon (see {@link MemoryAddons}): reset to a lease's issue time whenever the Library sends
 * one, moved on by each start that loads it.
 */
public final class PrivateStore {
	/** The largest jar the Library lists. */
	public static final int MAX_JAR = 64 * 1024 * 1024;
	private static final Pattern ID = Pattern.compile("[a-z][a-z0-9_-]{1,63}");
	private static final Pattern VERSION = Pattern.compile("[0-9A-Za-z.+-]{1,64}");
	private static final int MAX_SMALL = 8192;

	private PrivateStore() {
	}

	public static Path root(Path gameDir) {
		return gameDir.resolve("myriad").resolve("library").resolve("private");
	}

	private static Path dir(Path gameDir, String id) throws IOException {
		if (!ID.matcher(id).matches()) throw new IOException("not a mod id");
		return root(gameDir).resolve(id);
	}

	private static String version(String version) throws IOException {
		if (!VERSION.matcher(version).matches() || version.equals(".") || version.equals("..")) throw new IOException("not a version");
		return version;
	}

	/** The invite-only addons kept here, by id, with the version each loads. */
	public static Map<String, String> installed(Path gameDir) {
		Map<String, String> out = new TreeMap<>();
		Path root = root(gameDir);
		if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return out;
		try (DirectoryStream<Path> dirs = Files.newDirectoryStream(root)) {
			for (Path d : dirs) {
				String id = d.getFileName().toString();
				if (!ID.matcher(id).matches() || !Files.isDirectory(d, LinkOption.NOFOLLOW_LINKS)) continue;
				String current = small(d.resolve("current"));
				if (current != null && VERSION.matcher(current.strip()).matches()) out.put(id, current.strip());
			}
		} catch (IOException | RuntimeException ignored) {
			// What could be read is what there is.
		}
		return out;
	}

	public static byte[] sealed(Path gameDir, String id, String version) throws IOException {
		Path file = dir(gameDir, id).resolve(version(version) + ".sealed");
		if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_JAR + 64) throw new IOException("its file is missing");
		return Files.readAllBytes(file);
	}

	/** The lease kept for that version, as text, or null. */
	public static @Nullable String lease(Path gameDir, String id, String version) {
		try {
			return small(dir(gameDir, id).resolve(version(version) + ".lease"));
		} catch (IOException e) {
			return null;
		}
	}

	/** Keeps a lease from the Library; its issue time (the API's clock) becomes the addon's {@link #seen} time. */
	public static void putLease(Path gameDir, String id, String version, String text) throws IOException {
		Path dir = dir(gameDir, id);
		write(dir.resolve(version(version) + ".lease"), text.getBytes(StandardCharsets.UTF_8));
		Files.deleteIfExists(dir.resolve("note"));
		resetSeen(dir, text);
	}

	/**
	 * The latest time (unix seconds) Myriad has seen for {@code id}, or 0. A clock that reads well before it has been
	 * set back, which would otherwise stretch an old lease past its end.
	 */
	public static long seen(Path gameDir, String id) {
		try {
			String s = small(dir(gameDir, id).resolve("seen"));
			return s == null ? 0 : Math.max(0, Long.parseLong(s.strip()));
		} catch (IOException | NumberFormatException e) {
			return 0;
		}
	}

	/** Moves {@link #seen} on to {@code at}; never back. */
	public static void saw(Path gameDir, String id, long at) throws IOException {
		if (at <= seen(gameDir, id)) return;
		write(dir(gameDir, id).resolve("seen"), (at + "\n").getBytes(StandardCharsets.UTF_8));
	}

	private static void resetSeen(Path dir, String leaseText) throws IOException {
		long issued;
		try {
			issued = Lease.parse(leaseText).issued();
		} catch (IOException e) {
			return;
		}
		write(dir.resolve("seen"), (issued + "\n").getBytes(StandardCharsets.UTF_8));
	}

	/** Forgets the lease (the addon won't load) and keeps {@code why} to show. */
	public static void dropLease(Path gameDir, String id, String version, String why) throws IOException {
		Path dir = dir(gameDir, id);
		Files.deleteIfExists(dir.resolve(version(version) + ".lease"));
		write(dir.resolve("note"), why.getBytes(StandardCharsets.UTF_8));
	}

	/** Why there's no lease, if the Library said. */
	public static @Nullable String note(Path gameDir, String id) {
		try {
			String s = small(dir(gameDir, id).resolve("note"));
			return s == null || s.isBlank() ? null : s.strip();
		} catch (IOException e) {
			return null;
		}
	}

	/** Keeps a version (sealed jar and lease) and makes it the one that loads; older versions are cleared out. */
	public static void install(Path gameDir, String id, String version, byte[] sealed, String lease) throws IOException {
		Path dir = dir(gameDir, id);
		version(version);
		Files.createDirectories(dir);
		write(dir.resolve(version + ".sealed"), sealed);
		write(dir.resolve(version + ".lease"), lease.getBytes(StandardCharsets.UTF_8));
		write(dir.resolve("current"), (version + "\n").getBytes(StandardCharsets.UTF_8));
		Files.deleteIfExists(dir.resolve("note"));
		resetSeen(dir, lease);
		try (DirectoryStream<Path> files = Files.newDirectoryStream(dir)) {
			for (Path f : files) {
				String name = f.getFileName().toString();
				boolean old = (name.endsWith(".sealed") || name.endsWith(".lease")) && !name.equals(version + ".sealed") && !name.equals(version + ".lease");
				if (old || name.endsWith(".tmp")) Files.deleteIfExists(f);
			}
		}
	}

	/** Marks {@code id} to be removed the next time the game starts ({@code name}: what to call it then), or takes that back. */
	public static void setRemoving(Path gameDir, String id, @Nullable String name) throws IOException {
		Path mark = dir(gameDir, id).resolve("remove");
		if (name == null) Files.deleteIfExists(mark);
		else write(mark, name.getBytes(StandardCharsets.UTF_8));
	}

	/** The name {@code id} was marked for removal under, or null when it isn't. */
	public static @Nullable String removing(Path gameDir, String id) {
		try {
			String s = small(dir(gameDir, id).resolve("remove"));
			return s == null ? null : s.isBlank() ? id : s.strip();
		} catch (IOException e) {
			return null;
		}
	}

	public static void remove(Path gameDir, String id) throws IOException {
		Path dir = dir(gameDir, id);
		if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return;
		try (DirectoryStream<Path> files = Files.newDirectoryStream(dir)) {
			for (Path f : files) if (!Files.isDirectory(f, LinkOption.NOFOLLOW_LINKS)) Files.delete(f);
		}
		Files.delete(dir);
	}

	private static @Nullable String small(Path file) throws IOException {
		if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_SMALL) return null;
		return Files.readString(file, StandardCharsets.UTF_8);
	}

	/** Written owner-only where the system has such permissions, to a new file moved into place. */
	private static void write(Path file, byte[] bytes) throws IOException {
		Files.createDirectories(file.getParent());
		// A name of its own, so a renewal and an update writing at once don't trip over one another's file.
		Path tmp = file.resolveSibling(file.getFileName() + "." + Long.toHexString(java.util.concurrent.ThreadLocalRandom.current().nextLong()) + ".tmp");
		try {
			try (SeekableByteChannel out = create(tmp)) {
				ByteBuffer b = ByteBuffer.wrap(bytes);
				while (b.hasRemaining()) out.write(b);
			}
			try {
				Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
			}
		} finally {
			Files.deleteIfExists(tmp);
		}
	}

	/** A new file (never an existing one, or a link's target), owner-only from its first byte where that exists. */
	private static SeekableByteChannel create(Path path) throws IOException {
		Set<StandardOpenOption> opts = Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
		try {
			return Files.newByteChannel(path, opts, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
		} catch (UnsupportedOperationException e) {
			return Files.newByteChannel(path, opts); // Windows: the profile folder's own permissions apply.
		}
	}
}
