package dev.myriadclient.impl.loader;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.AccessMode;
import java.nio.file.CopyOption;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.ProviderMismatchException;
import java.nio.file.ReadOnlyFileSystemException;
import java.nio.file.StandardOpenOption;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileAttributeView;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.nio.file.spi.FileSystemProvider;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * A read-only file system over an addon's entries held in memory, so everything that takes a {@link Path} (Fabric's
 * mod container, resource packs, icons) reads the addon without a file on disk.
 *
 * <p>It is never installed with the JDK: paths are only reachable through {@link #root()}, and a URI of its scheme
 * can't be turned back into a path. JDK only: it loads before the game's libraries are available.
 */
final class MemoryFs extends FileSystem {
	static final String SCHEME = "myriad-addon-fs";
	private static final Provider PROVIDER = new Provider();
	private static final FileTime EPOCH = FileTime.fromMillis(0);

	private final String id;
	private final Map<String, byte[]> files;
	private final Map<String, Set<String>> dirs = new HashMap<>();
	private final MemPath root = new MemPath(this, true, new String[0]);

	/** {@code files} maps entry names ({@code a/b.png}, no leading slash) to their bytes; it is not copied. */
	MemoryFs(String id, Map<String, byte[]> files) {
		this.id = id;
		this.files = files;
		dirs.put("", new TreeSet<>());
		for (String name : files.keySet()) {
			String child = name;
			for (int cut; (cut = child.lastIndexOf('/')) >= 0; ) {
				String parent = child.substring(0, cut);
				boolean known = dirs.containsKey(parent);
				dirs.computeIfAbsent(parent, k -> new TreeSet<>()).add(child.substring(cut + 1));
				if (known) break;
				child = parent;
			}
			if (child.indexOf('/') < 0) dirs.get("").add(child);
		}
	}

	/** The directory holding the addon's entries. */
	Path root() {
		return root;
	}

	@Override
	public FileSystemProvider provider() {
		return PROVIDER;
	}

	@Override
	public void close() {
		// Lives as long as the game: a mod container's root must stay open.
	}

	@Override
	public boolean isOpen() {
		return true;
	}

	@Override
	public boolean isReadOnly() {
		return true;
	}

	@Override
	public String getSeparator() {
		return "/";
	}

	@Override
	public Iterable<Path> getRootDirectories() {
		return List.of(root);
	}

	@Override
	public Iterable<FileStore> getFileStores() {
		return List.of();
	}

	@Override
	public Set<String> supportedFileAttributeViews() {
		return Set.of("basic");
	}

	@Override
	public Path getPath(String first, String... more) {
		StringBuilder all = new StringBuilder(first);
		for (String m : more) if (!m.isEmpty()) all.append('/').append(m);
		return parse(all.toString());
	}

	@Override
	public PathMatcher getPathMatcher(String syntaxAndPattern) {
		int colon = syntaxAndPattern.indexOf(':');
		if (colon <= 0) throw new IllegalArgumentException(syntaxAndPattern);
		String syntax = syntaxAndPattern.substring(0, colon), pattern = syntaxAndPattern.substring(colon + 1);
		Pattern regex = switch (syntax) {
			case "regex" -> Pattern.compile(pattern);
			case "glob" -> Pattern.compile(globToRegex(pattern));
			default -> throw new UnsupportedOperationException(syntax);
		};
		return p -> regex.matcher(p.toString()).matches();
	}

	private static String globToRegex(String glob) {
		StringBuilder out = new StringBuilder();
		for (int i = 0; i < glob.length(); i++) {
			char c = glob.charAt(i);
			switch (c) {
				case '*' -> {
					if (i + 1 < glob.length() && glob.charAt(i + 1) == '*') {
						out.append(".*");
						i++;
					} else {
						out.append("[^/]*");
					}
				}
				case '?' -> out.append("[^/]");
				default -> out.append(Pattern.quote(String.valueOf(c)));
			}
		}
		return out.toString();
	}

	@Override
	public UserPrincipalLookupService getUserPrincipalLookupService() {
		throw new UnsupportedOperationException();
	}

	@Override
	public WatchService newWatchService() {
		throw new UnsupportedOperationException();
	}

	@Override
	public String toString() {
		return "MemoryFs[" + id + "]";
	}

	private MemPath parse(String text) {
		boolean absolute = text.startsWith("/");
		List<String> names = new ArrayList<>();
		for (String part : text.split("/")) if (!part.isEmpty()) names.add(part);
		return new MemPath(this, absolute, names.toArray(String[]::new));
	}

	private static MemPath mine(Path path) {
		if (path instanceof MemPath p) return p;
		throw new ProviderMismatchException();
	}

	/** The entry name a path points at ({@code a/b.png}, or "" for the root). */
	private static String key(MemPath path) {
		return String.join("/", path.toAbsolutePath().normalize().names);
	}

	/** The file's bytes, or null when the path isn't a file. */
	private byte[] file(MemPath path) {
		return files.get(key(path));
	}

	private boolean directory(MemPath path) {
		return dirs.containsKey(key(path));
	}

	private Attributes attributes(MemPath path) throws NoSuchFileException {
		byte[] bytes = file(path);
		if (bytes != null) return new Attributes(false, bytes.length, key(path));
		if (directory(path)) return new Attributes(true, 0, key(path));
		throw new NoSuchFileException(path.toString());
	}

	private record Attributes(boolean isDirectory, long size, String key) implements BasicFileAttributes {
		@Override
		public FileTime lastModifiedTime() {
			return EPOCH;
		}

		@Override
		public FileTime lastAccessTime() {
			return EPOCH;
		}

		@Override
		public FileTime creationTime() {
			return EPOCH;
		}

		@Override
		public boolean isRegularFile() {
			return !isDirectory;
		}

		@Override
		public boolean isSymbolicLink() {
			return false;
		}

		@Override
		public boolean isOther() {
			return false;
		}

		@Override
		public Object fileKey() {
			return key;
		}
	}

	private static final class MemPath implements Path {
		private final MemoryFs fs;
		private final boolean absolute;
		private final String[] names;

		MemPath(MemoryFs fs, boolean absolute, String[] names) {
			this.fs = fs;
			this.absolute = absolute;
			this.names = names;
		}

		@Override
		public FileSystem getFileSystem() {
			return fs;
		}

		@Override
		public boolean isAbsolute() {
			return absolute;
		}

		@Override
		public Path getRoot() {
			return absolute ? fs.root : null;
		}

		@Override
		public Path getFileName() {
			return names.length == 0 ? null : new MemPath(fs, false, new String[]{names[names.length - 1]});
		}

		@Override
		public Path getParent() {
			if (names.length == 0 || (names.length == 1 && !absolute)) return null;
			return new MemPath(fs, absolute, Arrays.copyOf(names, names.length - 1));
		}

		@Override
		public int getNameCount() {
			return names.length;
		}

		@Override
		public Path getName(int index) {
			if (index < 0 || index >= names.length) throw new IllegalArgumentException();
			return new MemPath(fs, false, new String[]{names[index]});
		}

		@Override
		public Path subpath(int begin, int end) {
			if (begin < 0 || end > names.length || begin >= end) throw new IllegalArgumentException();
			return new MemPath(fs, false, Arrays.copyOfRange(names, begin, end));
		}

		@Override
		public boolean startsWith(Path other) {
			if (!(other instanceof MemPath o) || o.fs != fs || o.absolute != absolute || o.names.length > names.length) return false;
			return Arrays.equals(o.names, 0, o.names.length, names, 0, o.names.length);
		}

		@Override
		public boolean endsWith(Path other) {
			if (!(other instanceof MemPath o) || o.fs != fs || o.names.length > names.length) return false;
			if (o.absolute) return absolute && Arrays.equals(o.names, names);
			return Arrays.equals(o.names, 0, o.names.length, names, names.length - o.names.length, names.length);
		}

		@Override
		public MemPath normalize() {
			List<String> out = new ArrayList<>();
			for (String n : names) {
				if (n.equals(".")) continue;
				if (n.equals("..")) {
					if (!out.isEmpty() && !out.getLast().equals("..")) out.removeLast();
					else if (!absolute) out.add(n);
				} else {
					out.add(n);
				}
			}
			return out.size() == names.length ? this : new MemPath(fs, absolute, out.toArray(String[]::new));
		}

		@Override
		public Path resolve(Path other) {
			MemPath o = mine(other);
			if (o.absolute) return o;
			if (o.names.length == 0) return this;
			String[] all = Arrays.copyOf(names, names.length + o.names.length);
			System.arraycopy(o.names, 0, all, names.length, o.names.length);
			return new MemPath(fs, absolute, all);
		}

		@Override
		public Path resolve(String other) {
			return resolve(fs.parse(other));
		}

		@Override
		public Path relativize(Path other) {
			MemPath o = mine(other);
			if (o.absolute != absolute) throw new IllegalArgumentException("one path is absolute, the other isn't");
			int same = 0;
			while (same < names.length && same < o.names.length && names[same].equals(o.names[same])) same++;
			List<String> out = new ArrayList<>();
			for (int i = same; i < names.length; i++) out.add("..");
			out.addAll(Arrays.asList(o.names).subList(same, o.names.length));
			return new MemPath(fs, false, out.toArray(String[]::new));
		}

		@Override
		public URI toUri() {
			try {
				return new URI(SCHEME, null, "/" + fs.id + "/" + key(this), null);
			} catch (java.net.URISyntaxException e) {
				throw new IllegalStateException(e);
			}
		}

		@Override
		public MemPath toAbsolutePath() {
			return absolute ? this : new MemPath(fs, true, names);
		}

		@Override
		public Path toRealPath(LinkOption... options) throws IOException {
			MemPath real = toAbsolutePath().normalize();
			fs.attributes(real);
			return real;
		}

		@Override
		public WatchKey register(WatchService watcher, WatchEvent.Kind<?>[] events, WatchEvent.Modifier... modifiers) {
			throw new UnsupportedOperationException();
		}

		@Override
		public int compareTo(Path other) {
			return toString().compareTo(mine(other).toString());
		}

		@Override
		public boolean equals(Object o) {
			return o instanceof MemPath p && p.fs == fs && p.absolute == absolute && Arrays.equals(p.names, names);
		}

		@Override
		public int hashCode() {
			return 31 * Arrays.hashCode(names) + (absolute ? 1 : 0);
		}

		@Override
		public String toString() {
			return (absolute ? "/" : "") + String.join("/", names);
		}
	}

	private static final class Provider extends FileSystemProvider {
		@Override
		public String getScheme() {
			return SCHEME;
		}

		@Override
		public FileSystem newFileSystem(URI uri, Map<String, ?> env) {
			throw new UnsupportedOperationException();
		}

		@Override
		public FileSystem getFileSystem(URI uri) {
			throw new FileSystemNotFoundException(uri.toString());
		}

		@Override
		public Path getPath(URI uri) {
			throw new FileSystemNotFoundException(uri.toString());
		}

		@Override
		public InputStream newInputStream(Path path, OpenOption... options) throws IOException {
			readOnly(Set.of(options));
			return new ByteArrayInputStream(bytes(mine(path)));
		}

		@Override
		public SeekableByteChannel newByteChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs) throws IOException {
			readOnly(options);
			return new Channel(bytes(mine(path)));
		}

		private static void readOnly(Set<? extends OpenOption> options) {
			for (OpenOption o : options) {
				if (o != StandardOpenOption.READ && !(o instanceof LinkOption)) throw new ReadOnlyFileSystemException();
			}
		}

		private static byte[] bytes(MemPath path) throws IOException {
			byte[] bytes = path.fs.file(path);
			if (bytes == null) throw new NoSuchFileException(path.toString());
			return bytes;
		}

		@Override
		public DirectoryStream<Path> newDirectoryStream(Path dir, DirectoryStream.Filter<? super Path> filter) throws IOException {
			MemPath d = mine(dir);
			Set<String> children = d.fs.dirs.get(key(d));
			if (children == null) {
				if (d.fs.file(d) != null) throw new NotDirectoryException(dir.toString());
				throw new NoSuchFileException(dir.toString());
			}
			List<Path> out = new ArrayList<>();
			for (String child : children) {
				Path p = d.resolve(child);
				if (filter == null || filter.accept(p)) out.add(p);
			}
			return new DirectoryStream<>() {
				@Override
				public Iterator<Path> iterator() {
					return out.iterator();
				}

				@Override
				public void close() {
				}
			};
		}

		@Override
		public void createDirectory(Path dir, FileAttribute<?>... attrs) {
			throw new ReadOnlyFileSystemException();
		}

		@Override
		public void delete(Path path) {
			throw new ReadOnlyFileSystemException();
		}

		@Override
		public void copy(Path source, Path target, CopyOption... options) {
			throw new ReadOnlyFileSystemException();
		}

		@Override
		public void move(Path source, Path target, CopyOption... options) {
			throw new ReadOnlyFileSystemException();
		}

		@Override
		public boolean isSameFile(Path a, Path b) {
			return a instanceof MemPath x && b instanceof MemPath y && x.fs == y.fs && key(x).equals(key(y));
		}

		@Override
		public boolean isHidden(Path path) {
			return false;
		}

		@Override
		public FileStore getFileStore(Path path) {
			throw new UnsupportedOperationException();
		}

		@Override
		public void checkAccess(Path path, AccessMode... modes) throws IOException {
			MemPath p = mine(path);
			p.fs.attributes(p);
			for (AccessMode m : modes) if (m != AccessMode.READ) throw new AccessDeniedException(path.toString());
		}

		@Override
		public <V extends FileAttributeView> V getFileAttributeView(Path path, Class<V> type, LinkOption... options) {
			if (type != BasicFileAttributeView.class) return null;
			MemPath p = mine(path);
			return type.cast(new BasicFileAttributeView() {
				@Override
				public String name() {
					return "basic";
				}

				@Override
				public BasicFileAttributes readAttributes() throws IOException {
					return p.fs.attributes(p);
				}

				@Override
				public void setTimes(FileTime lastModifiedTime, FileTime lastAccessTime, FileTime createTime) {
					throw new ReadOnlyFileSystemException();
				}
			});
		}

		@Override
		public <A extends BasicFileAttributes> A readAttributes(Path path, Class<A> type, LinkOption... options) throws IOException {
			if (type != BasicFileAttributes.class) throw new UnsupportedOperationException(type.getName());
			MemPath p = mine(path);
			return type.cast(p.fs.attributes(p));
		}

		@Override
		public Map<String, Object> readAttributes(Path path, String attributes, LinkOption... options) throws IOException {
			MemPath p = mine(path);
			Attributes a = p.fs.attributes(p);
			String wanted = attributes.startsWith("basic:") ? attributes.substring(6) : attributes;
			if (wanted.indexOf(':') >= 0) throw new UnsupportedOperationException(attributes);
			Map<String, Object> all = new HashMap<>();
			all.put("size", a.size());
			all.put("isDirectory", a.isDirectory());
			all.put("isRegularFile", a.isRegularFile());
			all.put("isSymbolicLink", false);
			all.put("isOther", false);
			all.put("lastModifiedTime", EPOCH);
			all.put("lastAccessTime", EPOCH);
			all.put("creationTime", EPOCH);
			all.put("fileKey", a.fileKey());
			if (wanted.equals("*")) return all;
			Map<String, Object> out = new HashMap<>();
			for (String name : wanted.split(",")) {
				if (!all.containsKey(name)) throw new IllegalArgumentException(name);
				out.put(name, all.get(name));
			}
			return out;
		}

		@Override
		public void setAttribute(Path path, String attribute, Object value, LinkOption... options) {
			throw new ReadOnlyFileSystemException();
		}
	}

	private static final class Channel implements SeekableByteChannel {
		private final byte[] bytes;
		private int at;
		private boolean open = true;

		Channel(byte[] bytes) {
			this.bytes = bytes;
		}

		@Override
		public int read(ByteBuffer dst) throws IOException {
			if (!open) throw new ClosedChannelException();
			if (at >= bytes.length) return -1;
			int n = Math.min(dst.remaining(), bytes.length - at);
			dst.put(bytes, at, n);
			at += n;
			return n;
		}

		@Override
		public int write(ByteBuffer src) {
			throw new NonWritableChannelException();
		}

		@Override
		public long position() {
			return at;
		}

		@Override
		public SeekableByteChannel position(long position) {
			if (position < 0) throw new IllegalArgumentException();
			at = (int) Math.min(position, bytes.length);
			return this;
		}

		@Override
		public long size() {
			return bytes.length;
		}

		@Override
		public SeekableByteChannel truncate(long size) {
			throw new NonWritableChannelException();
		}

		@Override
		public boolean isOpen() {
			return open;
		}

		@Override
		public void close() {
			open = false;
		}
	}
}
