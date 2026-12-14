package com.dazerstudios.streamannouncement.lang;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;

/**
 * Tokenizes template strings and builds composite Minecraft {@link MutableComponent} trees
 * so placeholder styles never bleed into surrounding text.
 */
public final class ComponentTemplateRenderer {
	private static final Pattern TOKEN_PATTERN = Pattern.compile("\\{([a-zA-Z0-9_.-]+)\\}");

	private ComponentTemplateRenderer() {
	}

	public static MutableComponent render(String template, Map<String, Component> placeholders) {
		return render(template, placeholders, Style.EMPTY);
	}

	public static MutableComponent render(String template, Map<String, Component> placeholders, Style baseStyle) {
		MutableComponent root = Component.empty();
		if (template == null || template.isEmpty()) {
			return root;
		}
		Style safeBase = baseStyle == null ? Style.EMPTY : baseStyle;
		Map<String, Component> safePlaceholders = placeholders == null ? Map.of() : placeholders;

		Matcher matcher = TOKEN_PATTERN.matcher(template);
		int cursor = 0;
		while (matcher.find()) {
			if (matcher.start() > cursor) {
				String literal = template.substring(cursor, matcher.start());
				root.append(Component.literal(literal).withStyle(safeBase));
			}
			String key = matcher.group(1);
			Component replacement = safePlaceholders.get(key);
			if (replacement != null) {
				root.append(replacement.copy());
			} else {
				root.append(Component.literal(matcher.group(0)).withStyle(safeBase));
			}
			cursor = matcher.end();
		}
		if (cursor < template.length()) {
			root.append(Component.literal(template.substring(cursor)).withStyle(safeBase));
		}
		return root;
	}

	public static Set<String> extractPlaceholders(String template) {
		Set<String> tokens = new LinkedHashSet<>();
		if (template == null || template.isEmpty()) {
			return tokens;
		}
		Matcher matcher = TOKEN_PATTERN.matcher(template);
		while (matcher.find()) {
			tokens.add(matcher.group(1));
		}
		return tokens;
	}
}
