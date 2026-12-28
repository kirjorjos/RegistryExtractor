package com.kirjorjos.registryextractor;

import java.io.FileWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

public class JSONWriter {

	public static String write(String path, JsonObject json) throws IOException {
		return write(resolve(path), json);
	}

	/**
	 * The absolute file a command argument names: a leading {@code ~} expands to the user's home
	 * directory and a path that resolves to a directory gets {@code registry.json} appended.
	 */
	public static Path resolve(String path) {
		if (path.startsWith("~")) {
			path = System.getProperty("user.home") + path.substring(1);
		}
		Path resolved = Paths.get(path).normalize().toAbsolutePath();
		if (Files.isDirectory(resolved)) {
			resolved = resolved.resolve("registry.json");
		}
		return resolved;
	}

	/** Whether a resolved output path asks for the zip archive instead of a plain JSON file. */
	public static boolean isZip(Path resolved) {
		Path name = resolved.getFileName();
		return name != null && name.toString().toLowerCase(Locale.ROOT).endsWith(".zip");
	}

	/**
	 * The file one locale's copy belongs in: {@code registry.json} becomes
	 * {@code registry-fr_FR.json} and a path without an extension gains {@code -fr_FR}.
	 */
	public static Path localePath(Path resolved, String locale) {
		return resolved.resolveSibling(localeName(resolved.getFileName().toString(), locale));
	}

	/** The file name a locale's copy carries inside the directory or zip archive. */
	public static String localeName(String name, String locale) {
		int dot = name.lastIndexOf('.');
		return dot > 0
				? name.substring(0, dot) + "-" + locale + name.substring(dot)
				: name + "-" + locale;
	}

	/** The pretty, member-sorted JSON text shared by plain files and the zip's registry member. */
	public static String toJson(JsonObject json) {
		Gson gson = new GsonBuilder().setPrettyPrinting().serializeNulls().create();
		return gson.toJson(sortMembers(json));
	}

	/** Compact member-sorted JSON used to order and dedupe recipe records. */
	public static String canonicalJson(JsonElement json) {
		Gson gson = new GsonBuilder().serializeNulls().disableHtmlEscaping().create();
		return gson.toJson(sortMembers(json));
	}

	public static String write(Path resolved, JsonObject json) throws IOException {

		Gson gson = new GsonBuilder().setPrettyPrinting().serializeNulls().create();

		// Sort object keys for deterministic output; array order is semantic.
		JsonElement sorted = sortMembers(json);

		try (FileWriter writer = new FileWriter(resolved.toString())) {
			gson.toJson(sorted, writer);
		} catch (IOException e) {
			RegistryExtractor.getLogger().info(resolved.toString());
			RegistryExtractor.getLogger().warn(e.getLocalizedMessage());
			throw e;
		}

		return resolved.toString();
	}

	private static JsonElement sortMembers(JsonElement element) {
		if (element.isJsonObject()) {
			JsonObject source = element.getAsJsonObject();
			List<String> keys = new ArrayList<>(source.keySet());
			Collections.sort(keys);
			JsonObject sorted = new JsonObject();
			for (String key : keys) {
				sorted.add(key, sortMembers(source.get(key)));
			}
			return sorted;
		}
		if (element.isJsonArray()) {
			JsonArray sorted = new JsonArray();
			for (JsonElement child : element.getAsJsonArray()) {
				sorted.add(sortMembers(child));
			}
			return sorted;
		}
		return element;
	}

}
