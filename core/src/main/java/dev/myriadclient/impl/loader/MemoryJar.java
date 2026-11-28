package dev.myriadclient.impl.loader;

import dev.myriadclient.impl.update.JarEntries;

import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * An addon's jar unpacked into memory, and the two ways the game reads it: a URL for the class loader
 * ({@code myriad-addon:///<id>/<entry>}, served by a handler of its own) and a directory for everything that takes
 * a {@link Path} ({@link MemoryFs}). Nothing is written to disk.
 */
public final class MemoryJar {
	/** What an addon may unpack to. */
	static final long MAX_UNPACKED = 256L << 20;
	static final int MAX_ENTRIES = 20_000;

	private final String id;
	private final Map<String, byte[]> entries;
	private final MemoryFs fs;

	private MemoryJar(String id, Map<String, byte[]> entries) {
		this.id = id;
		this.entries = entries;
		this.fs = new MemoryFs(id, entries);
	}

	/** Unpacks {@code jar} (read strictly, as Myriad reads every jar it checks). */
	public static MemoryJar of(String id, byte[] jar) throws IOException {
		JarEntries read = JarEntries.read(jar);
		if (read.entries().size() > MAX_ENTRIES) throw new IOException("the jar has too many entries");
		Map<String, byte[]> out = new HashMap<>();
		long total = 0;
		for (JarEntries.Entry e : read.entries().values()) {
			if (e.name().endsWith("/")) continue;
			total += e.size();
			if (e.size() > Integer.MAX_VALUE - 16 || total > MAX_UNPACKED) throw new IOException("the jar unpacks too large");
			out.put(e.name(), read.content(e.name(), (int) e.size()));
		}
		return new MemoryJar(id, out);
	}

	public String id() {
		return id;
	}

	/** The entries by name; not to be changed. */
	public Map<String, byte[]> entries() {
		return entries;
	}

	/** The directory holding the entries. */
	public Path root() {
		return fs.root();
	}

	/** The address the class loader reads this jar's classes and resources from. */
	public URL url() {
		try {
			return URL.of(new URI("myriad-addon", "", "/" + id + "/", null), new Handler("/" + id + "/", entries));
		} catch (URISyntaxException | IOException e) {
			throw new IllegalStateException(e);
		}
	}

	/** Serves the entries. It has no host, so nothing is ever looked up on the network. */
	private static final class Handler extends URLStreamHandler {
		/** The class loader asks every source for every name it looks up: a miss costs no stack trace. */
		private static final FileNotFoundException MISSING = new FileNotFoundException("not in this addon") {
			@Override
			public synchronized Throwable fillInStackTrace() {
				return this;
			}
		};
		private final String prefix;
		private final Map<String, byte[]> entries;

		Handler(String prefix, Map<String, byte[]> entries) {
			this.prefix = prefix;
			this.entries = entries;
		}

		@Override
		protected URLConnection openConnection(URL u) throws IOException {
			String path;
			try {
				path = new URI(u.getPath()).getPath();
			} catch (URISyntaxException e) {
				throw MISSING;
			}
			byte[] bytes = path != null && path.startsWith(prefix) ? entries.get(path.substring(prefix.length())) : null;
			if (bytes == null) throw MISSING;
			return new URLConnection(u) {
				@Override
				public void connect() {
				}

				@Override
				public InputStream getInputStream() {
					return new ByteArrayInputStream(bytes);
				}

				@Override
				public long getContentLengthLong() {
					return bytes.length;
				}
			};
		}

		@Override
		protected boolean equals(URL a, URL b) {
			return a.toExternalForm().equals(b.toExternalForm());
		}

		@Override
		protected int hashCode(URL u) {
			return u.toExternalForm().hashCode();
		}

		@Override
		protected boolean hostsEqual(URL a, URL b) {
			return true;
		}

		@Override
		protected InetAddress getHostAddress(URL u) {
			return null;
		}
	}
}
