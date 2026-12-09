package com.manoj.urlshortener.orchestration.scenarios;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Iterator;
import java.util.Map;

/**
 * A small JSON writer for the saved scenario files: two-space indent, LF line ends, object keys in the
 * order given, so the same data always produces the same bytes. Handles maps, iterables, strings,
 * numbers, booleans, enums, other objects by their {@code toString()}, and null.
 */
public final class JsonOut {

	private JsonOut() {
	}

	public static String toJson(Object value) {
		StringBuilder out = new StringBuilder();
		write(out, value, 0);
		return out.append('\n').toString();
	}

	private static void write(StringBuilder out, Object value, int depth) {
		if (value == null) {
			out.append("null");
		}
		else if (value instanceof Map<?, ?> map) {
			writeMap(out, map, depth);
		}
		else if (value instanceof Iterable<?> items) {
			writeList(out, items, depth);
		}
		else if (value instanceof Boolean || value instanceof Integer || value instanceof Long) {
			out.append(value);
		}
		else if (value instanceof Double || value instanceof Float) {
			out.append(BigDecimal.valueOf(((Number) value).doubleValue()).setScale(4, RoundingMode.HALF_UP)
					.stripTrailingZeros().toPlainString());
		}
		else {
			quote(out, value instanceof Enum<?> e ? e.name() : value.toString());
		}
	}

	private static void writeMap(StringBuilder out, Map<?, ?> map, int depth) {
		if (map.isEmpty()) {
			out.append("{}");
			return;
		}
		out.append("{\n");
		Iterator<? extends Map.Entry<?, ?>> it = map.entrySet().iterator();
		while (it.hasNext()) {
			Map.Entry<?, ?> entry = it.next();
			indent(out, depth + 1);
			quote(out, String.valueOf(entry.getKey()));
			out.append(": ");
			write(out, entry.getValue(), depth + 1);
			out.append(it.hasNext() ? ",\n" : "\n");
		}
		indent(out, depth);
		out.append('}');
	}

	private static void writeList(StringBuilder out, Iterable<?> items, int depth) {
		Iterator<?> it = items.iterator();
		if (!it.hasNext()) {
			out.append("[]");
			return;
		}
		out.append("[\n");
		while (it.hasNext()) {
			indent(out, depth + 1);
			write(out, it.next(), depth + 1);
			out.append(it.hasNext() ? ",\n" : "\n");
		}
		indent(out, depth);
		out.append(']');
	}

	private static void indent(StringBuilder out, int depth) {
		out.append("  ".repeat(depth));
	}

	private static void quote(StringBuilder out, String text) {
		out.append('"');
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			switch (c) {
				case '"' -> out.append("\\\"");
				case '\\' -> out.append("\\\\");
				case '\n' -> out.append("\\n");
				case '\r' -> out.append("\\r");
				case '\t' -> out.append("\\t");
				default -> {
					if (c < 0x20) {
						out.append(String.format("\\u%04x", (int) c));
					}
					else {
						out.append(c);
					}
				}
			}
		}
		out.append('"');
	}
}
