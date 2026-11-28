package dev.myriadclient.impl.loader;

import net.fabricmc.loader.impl.lib.gson.JsonReader;
import net.fabricmc.loader.impl.lib.gson.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads small JSON documents (the saved session, a lease answer) before the game's own libraries can be used, with
 * the reader Fabric Loader carries. Objects become maps, arrays lists, numbers and strings their text.
 */
final class Json {
	private static final int MAX_DEPTH = 8, MAX_ITEMS = 256;

	private Json() {
	}

	/** The document's top-level object. */
	static Map<String, Object> object(String text) throws IOException {
		try (JsonReader in = new JsonReader(new StringReader(text))) {
			if (in.peek() != JsonToken.BEGIN_OBJECT) throw new IOException("not a JSON object");
			Object v = value(in, 0);
			if (in.peek() != JsonToken.END_DOCUMENT) throw new IOException("more than one JSON value");
			@SuppressWarnings("unchecked")
			Map<String, Object> o = (Map<String, Object>) v;
			return o;
		} catch (RuntimeException e) {
			throw new IOException("not JSON", e);
		}
	}

	private static Object value(JsonReader in, int depth) throws IOException {
		if (depth > MAX_DEPTH) throw new IOException("JSON nested too deeply");
		switch (in.peek()) {
			case BEGIN_OBJECT -> {
				Map<String, Object> o = new LinkedHashMap<>();
				in.beginObject();
				while (in.hasNext()) {
					String name = in.nextName();
					if (o.size() >= MAX_ITEMS || o.put(name, value(in, depth + 1)) != null) throw new IOException("odd JSON object");
				}
				in.endObject();
				return o;
			}
			case BEGIN_ARRAY -> {
				List<Object> a = new ArrayList<>();
				in.beginArray();
				while (in.hasNext()) {
					if (a.size() >= MAX_ITEMS) throw new IOException("JSON list too long");
					a.add(value(in, depth + 1));
				}
				in.endArray();
				return a;
			}
			case STRING, NUMBER -> {
				return in.nextString();
			}
			case BOOLEAN -> {
				return in.nextBoolean();
			}
			default -> {
				in.skipValue();
				return "";
			}
		}
	}

	/** {@code o}'s text field {@code key} (a string or a number, as written), or an IOException. */
	static String text(Map<String, Object> o, String key) throws IOException {
		if (o.get(key) instanceof String s) return s;
		throw new IOException("no " + key);
	}

	@SuppressWarnings("unchecked")
	static Map<String, Object> child(Map<String, Object> o, String key) throws IOException {
		if (o.get(key) instanceof Map<?, ?> m) return (Map<String, Object>) m;
		throw new IOException("no " + key);
	}

	static List<Object> list(Map<String, Object> o, String key) throws IOException {
		if (o.get(key) instanceof List<?> l) return new ArrayList<>(l);
		throw new IOException("no " + key);
	}
}
