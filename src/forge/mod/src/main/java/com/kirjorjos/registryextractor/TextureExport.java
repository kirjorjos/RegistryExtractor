package com.kirjorjos.registryextractor;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Matrix4f;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ItemModelShaper;
import net.minecraft.client.renderer.entity.ItemRenderer;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.client.resources.model.ModelBakery;
import net.minecraft.client.resources.model.ModelResourceLocation;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.material.Fluid;
import net.minecraftforge.client.ForgeHooksClient;
import net.minecraftforge.client.extensions.common.IClientFluidTypeExtensions;
import net.minecraftforge.client.model.ForgeItemModelShaper;
import net.minecraftforge.registries.ForgeRegistries;

import org.lwjgl.opengl.GL11;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import javax.imageio.ImageIO;

/**
 * Collects the item and fluid art the docs site may render, plus a mapping from registry ids to
 * their files inside the zip.
 *
 * <p>The zip is an archive, not a second registry export: {@code registry.json} is byte-for-byte
 * the file a plain JSON extraction writes, {@code mapping.json} says which art files belong to
 * each {@code namespace:path} entry, and the files under {@code textures/} and {@code icons/} are
 * the raw PNGs from the loaded resource packs and the inventory-rendered item icons. The mapping
 * is what lets a consumer pull only the images it will draw.
 */
public final class TextureExport {
	public static final String MAPPING_FILE = "mapping.json";
	public static final int MAPPING_SCHEMA_VERSION = 2;

	private static final int ICON_SIZE = 64;
	private static final int MAX_PARENT_DEPTH = 64;

	private final ResourceManager resources;
	private final Minecraft minecraft;
	private final Map<String, byte[]> files = new TreeMap<>();
	private final Map<ResourceLocation, byte[]> loaded = new HashMap<>();
	private RenderTarget iconTarget;
	private boolean iconFailureLogged;
	private int iconsRendered;

	private TextureExport(ResourceManager resources, Minecraft minecraft) {
		this.resources = resources;
		this.minecraft = minecraft;
	}

	public static final class Archive {
		public final JsonObject mapping;
		public final Map<String, byte[]> textures;

		private Archive(JsonObject mapping, Map<String, byte[]> textures) {
			this.mapping = mapping;
			this.textures = textures;
		}
	}

	public static Archive capture(JsonObject registry) {
		Minecraft minecraft = Minecraft.getInstance();
		return new TextureExport(minecraft.getResourceManager(), minecraft).captureArchive(registry);
	}

	public static void writeZip(Path target, Map<String, byte[]> jsonFiles, Archive archive)
			throws IOException {
		Map<String, byte[]> entries = new TreeMap<>(jsonFiles);
		entries.put(MAPPING_FILE, JSONWriter.toJson(archive.mapping).getBytes(StandardCharsets.UTF_8));
		entries.putAll(archive.textures);

		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(target))) {
			for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
				ZipEntry item = new ZipEntry(entry.getKey());
				// A fixed timestamp and sorted entry order make two runs of the same inputs byte-identical.
				item.setTime(0L);
				zip.putNextEntry(item);
				zip.write(entry.getValue());
				zip.closeEntry();
			}
		}
	}

	private Archive captureArchive(JsonObject registry) {
		JsonObject mapping = new JsonObject();
		mapping.addProperty("schemaVersion", MAPPING_SCHEMA_VERSION);

		JsonObject items = new JsonObject();
		List<String[]> iconRequests = new ArrayList<>();
		JsonObject itemRoot = registry.getAsJsonObject("items");
		if (itemRoot != null) {
			for (String namespace : new TreeSet<>(itemRoot.keySet())) {
				JsonObject byPath = itemRoot.getAsJsonObject(namespace);
				if (byPath == null) {
					continue;
				}
				for (String path : new TreeSet<>(byPath.keySet())) {
					JsonObject entry = new JsonObject();
					entry.add("textures", strings(captureItem(namespace, path)));
					items.add(namespace + ":" + path, entry);
					iconRequests.add(new String[] {namespace, path});
				}
			}
		}
		Map<String, byte[]> icons = renderIcons(iconRequests);
		for (Map.Entry<String, byte[]> icon : icons.entrySet()) {
			JsonObject entry = items.getAsJsonObject(icon.getKey());
			if (entry != null) {
				String zipPath = "icons/items/" + icon.getKey().replace(':', '/') + ".png";
				entry.addProperty("icon", zipPath);
				files.put(zipPath, icon.getValue());
			}
		}
		mapping.add("items", items);

		JsonObject fluids = new JsonObject();
		JsonObject fluidRoot = registry.getAsJsonObject("fluids");
		if (fluidRoot != null) {
			for (String namespace : new TreeSet<>(fluidRoot.keySet())) {
				JsonObject byPath = fluidRoot.getAsJsonObject(namespace);
				if (byPath == null) {
					continue;
				}
				for (String path : new TreeSet<>(byPath.keySet())) {
					fluids.add(namespace + ":" + path, captureFluid(namespace, path));
				}
			}
		}
		mapping.add("fluids", fluids);
		RegistryExtractor.getLogger().info("zip art: {} item icons rendered", iconsRendered);
		return new Archive(mapping, files);
	}

	private List<String> captureItem(String namespace, String path) {
		Set<String> zipPaths = new TreeSet<>();
		collectItemModel(itemModelId(namespace, path), new HashSet<>(), zipPaths);
		return new ArrayList<>(zipPaths);
	}

	private void collectItemModel(String modelId, Set<ResourceLocation> visited, Set<String> zipPaths) {
		ResourceLocation location = modelLocation(modelId);
		if (location == null || !visited.add(location)) {
			return;
		}
		ResolvedModel model = resolveModel(modelId);
		for (String reference : model.textures.values()) {
			ResourceLocation texture = textureResource(resolveReference(reference, model.textures, new HashSet<>()));
			if (texture == null) {
				continue;
			}
			byte[] bytes = load(texture);
			if (bytes == null) {
				continue;
			}
			String zipPath = zipPath(texture);
			files.putIfAbsent(zipPath, bytes);
			zipPaths.add(zipPath);
		}
		for (String overrideModel : model.overrides) {
			collectItemModel(overrideModel, visited, zipPaths);
		}
	}

	/**
	 * The item model the game itself resolves for the item, so mods that register a model under a
	 * different path than {@code item/<registry path>} still contribute their textures.
	 */
	private static String itemModelId(String namespace, String path) {
		Item item;
		try {
			item = ForgeRegistries.ITEMS.getValue(new ResourceLocation(namespace, path));
		} catch (RuntimeException e) {
			item = null;
		}
		if (item != null) {
			ItemModelShaper shaper = Minecraft.getInstance().getItemRenderer().getItemModelShaper();
			if (shaper instanceof ForgeItemModelShaper) {
				ModelResourceLocation location = ((ForgeItemModelShaper) shaper).getLocation(new ItemStack(item));
				if (location != null && !ModelBakery.MISSING_MODEL_LOCATION.equals(location)) {
					String modelPath = location.getPath();
					if ("inventory".equals(location.getVariant()) && !modelPath.startsWith("item/")) {
						modelPath = "item/" + modelPath;
					}
					return location.getNamespace() + ":" + modelPath;
				}
			}
		}
		return namespace + ":item/" + path;
	}

	/**
	 * Renders the inventory icons for every item on the client's render thread.
	 *
	 * <p>The extraction command runs on the integrated server thread, while the game's item renderer
	 * (and OpenGL) is only usable on the render thread. All icons are batched into one task there so
	 * waiting for one frame does not cost a tick per item.
	 */
	private Map<String, byte[]> renderIcons(List<String[]> requests) {
		if (requests.isEmpty()) {
			return Map.of();
		}
		if (minecraft.isSameThread()) {
			return renderIconsNow(requests);
		}
		CompletableFuture<Map<String, byte[]>> future = new CompletableFuture<>();
		minecraft.execute(() -> {
			try {
				future.complete(renderIconsNow(requests));
			} catch (Throwable e) {
				future.completeExceptionally(e);
			}
		});
		try {
			return future.join();
		} catch (CompletionException e) {
			RegistryExtractor.getLogger().warn("could not render item icons: {}",
					e.getCause() == null ? e.toString() : e.getCause().toString());
			return Map.of();
		}
	}

	private Map<String, byte[]> renderIconsNow(List<String[]> requests) {
		Map<String, byte[]> rendered = new LinkedHashMap<>();
		try {
			for (String[] request : requests) {
				String namespace = request[0];
				String path = request[1];
				Item item;
				try {
					item = ForgeRegistries.ITEMS.getValue(new ResourceLocation(namespace, path));
				} catch (RuntimeException e) {
					item = null;
				}
				if (item == null) {
					continue;
				}
				try {
					byte[] bytes = renderIcon(namespace, path, item);
					if (bytes != null) {
						rendered.put(namespace + ":" + path, bytes);
						iconsRendered++;
					}
				} catch (Exception | LinkageError e) {
					if (!iconFailureLogged) {
						iconFailureLogged = true;
						RegistryExtractor.getLogger().warn("could not render icon for {}:{}: {}",
								namespace, path, e.toString(), e);
					}
				}
			}
		} finally {
			destroyIconTarget();
		}
		return rendered;
	}

	private byte[] renderIcon(String namespace, String path, Item item) throws IOException {
		ItemRenderer renderer = minecraft.getItemRenderer();
		ItemStack stack = new ItemStack(item);
		BakedModel model = renderer.getModel(stack, null, null, 0);
		BakedModel missing = renderer.getItemModelShaper().getModelManager().getMissingModel();
		if (model == null || model == missing) {
			if (!"air".equals(path) && !"empty".equals(path)) {
				RegistryExtractor.getLogger().debug("icon skipped for {}:{}: model={} missing={}",
						namespace, path,
						model == null ? "null" : model.getClass().getName(),
						missing == null ? "null" : missing.getClass().getName());
			}
			return null;
		}

		RenderTarget target = iconTarget();
		RenderTarget main = minecraft.getMainRenderTarget();
		RenderSystem.backupProjectionMatrix();
		PoseStack modelView = RenderSystem.getModelViewStack();
		modelView.pushPose();
		ByteBuffer pixels = ByteBuffer.allocateDirect(ICON_SIZE * ICON_SIZE * 4)
				.order(ByteOrder.nativeOrder());
		try {
			target.setClearColor(0.0f, 0.0f, 0.0f, 0.0f);
			target.clear(Minecraft.ON_OSX);
			target.bindWrite(true);
			float farPlane = ForgeHooksClient.getGuiFarPlane();
			RenderSystem.setProjectionMatrix(
					Matrix4f.orthographic(0.0f, 16.0f, 16.0f, 0.0f, 1000.0f, farPlane));
			modelView.setIdentity();
			// Match GameRenderer's GUI transform: the ortho near plane is 1000 in front of z = 0.
			modelView.translate(0.0, 0.0, 1000.0 - farPlane);
			RenderSystem.applyModelViewMatrix();
			RenderSystem.enableDepthTest();
			RenderSystem.depthFunc(GL11.GL_LEQUAL);
			RenderSystem.enableBlend();

			renderer.renderGuiItem(stack, 0, 0);

			RenderSystem.readPixels(0, 0, ICON_SIZE, ICON_SIZE,
					GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, pixels);
		} finally {
			main.bindWrite(true);
			modelView.popPose();
			RenderSystem.applyModelViewMatrix();
			RenderSystem.restoreProjectionMatrix();
		}

		BufferedImage image = new BufferedImage(ICON_SIZE, ICON_SIZE, BufferedImage.TYPE_INT_ARGB);
		boolean opaque = false;
		for (int y = 0; y < ICON_SIZE; y++) {
			int row = (ICON_SIZE - 1 - y) * ICON_SIZE * 4;
			for (int x = 0; x < ICON_SIZE; x++) {
				int offset = row + x * 4;
				int r = pixels.get(offset) & 0xFF;
				int g = pixels.get(offset + 1) & 0xFF;
				int b = pixels.get(offset + 2) & 0xFF;
				int a = pixels.get(offset + 3) & 0xFF;
				if (a != 0) {
					opaque = true;
				}
				image.setRGB(x, y, (a << 24) | (r << 16) | (g << 8) | b);
			}
		}
		if (!opaque) {
			if (!iconFailureLogged) {
				iconFailureLogged = true;
				RegistryExtractor.getLogger().warn(
						"icon rendered transparent for {}:{} (gl error {})", namespace, path,
						GL11.glGetError());
			}
			return null;
		}
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ImageIO.write(image, "png", out);
		return out.toByteArray();
	}

	private RenderTarget iconTarget() {
		if (iconTarget == null) {
			iconTarget = new TextureTarget(ICON_SIZE, ICON_SIZE, true, false);
		}
		return iconTarget;
	}

	private void destroyIconTarget() {
		if (iconTarget != null) {
			iconTarget.destroyBuffers();
			iconTarget = null;
		}
	}

	private JsonObject captureFluid(String namespace, String path) {
		JsonObject entry = new JsonObject();
		Set<String> zipPaths = new TreeSet<>();
		Fluid fluid;
		try {
			fluid = ForgeRegistries.FLUIDS.getValue(new ResourceLocation(namespace, path));
		} catch (RuntimeException e) {
			fluid = null;
		}
		if (fluid != null) {
			try {
				IClientFluidTypeExtensions extensions = IClientFluidTypeExtensions.of(fluid);
				if (extensions != null) {
					int tint = extensions.getTintColor();
					if ((tint >>> 24) != 0) {
						entry.addProperty("tint", String.format("#%06X", tint & 0xFFFFFF));
					}
					extensions.getTextures()
							.filter(Objects::nonNull)
							.forEach(id -> {
								ResourceLocation texture = textureResource(id.toString());
								if (texture == null) {
									return;
								}
								byte[] bytes = load(texture);
								if (bytes == null) {
									return;
								}
								String zipPath = zipPath(texture);
								files.putIfAbsent(zipPath, bytes);
								zipPaths.add(zipPath);
							});
				}
			} catch (RuntimeException e) {
				RegistryExtractor.getLogger().warn("could not resolve textures for fluid {}:{}: {}",
						namespace, path, e.toString());
			}
		}
		entry.add("textures", strings(new ArrayList<>(zipPaths)));
		return entry;
	}

	private static final class ResolvedModel {
		final Map<String, String> textures = new LinkedHashMap<>();
		final Set<String> overrides = new LinkedHashSet<>();
	}

	/** Merges the model's parent chain (parents first) and collects its override model ids. */
	private ResolvedModel resolveModel(String modelId) {
		List<JsonObject> chain = new ArrayList<>();
		Set<ResourceLocation> seen = new HashSet<>();
		String current = modelId;
		while (current != null && chain.size() < MAX_PARENT_DEPTH) {
			ResourceLocation location = modelLocation(current);
			if (location == null || !seen.add(location)) {
				break;
			}
			JsonObject model = readModel(location);
			if (model == null) {
				break;
			}
			chain.add(model);
			JsonElement parent = model.get("parent");
			current = isString(parent) ? parent.getAsString() : null;
		}

		ResolvedModel resolved = new ResolvedModel();
		for (int i = chain.size() - 1; i >= 0; i--) {
			JsonObject model = chain.get(i);
			JsonElement declared = model.get("textures");
			if (declared != null && declared.isJsonObject()) {
				for (Map.Entry<String, JsonElement> entry : declared.getAsJsonObject().entrySet()) {
					if (isString(entry.getValue())) {
						resolved.textures.put(entry.getKey(), entry.getValue().getAsString());
					}
				}
			}
			JsonElement overrides = model.get("overrides");
			if (overrides != null && overrides.isJsonArray()) {
				for (JsonElement override : overrides.getAsJsonArray()) {
					if (!override.isJsonObject()) {
						continue;
					}
					JsonElement overrideModel = override.getAsJsonObject().get("model");
					if (isString(overrideModel)) {
						resolved.overrides.add(overrideModel.getAsString());
					}
				}
			}
		}
		return resolved;
	}

	private JsonObject readModel(ResourceLocation location) {
		byte[] bytes = load(location);
		if (bytes == null) {
			return null;
		}
		try (JsonReader reader = new JsonReader(
				new StringReader(new String(bytes, StandardCharsets.UTF_8)))) {
			// Minecraft's model loader uses lenient Gson parsing; some mod models carry trailing data
			// (Integrated Dynamics' stairs item models end with an extra `s`) that the game ignores.
			reader.setLenient(true);
			JsonElement parsed = JsonParser.parseReader(reader);
			return parsed != null && parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
		} catch (IOException | RuntimeException e) {
			RegistryExtractor.getLogger().debug("could not parse model {}: {}", location, e.toString());
			return null;
		}
	}

	private static ResourceLocation modelLocation(String modelId) {
		String namespace;
		String path;
		ResourceLocation parsed = ResourceLocation.tryParse(modelId);
		if (parsed != null) {
			namespace = parsed.getNamespace();
			path = parsed.getPath();
		} else if (modelId.contains(":")) {
			namespace = modelId.substring(0, modelId.indexOf(':'));
			path = modelId.substring(modelId.indexOf(':') + 1);
		} else {
			namespace = "minecraft";
			path = modelId;
		}
		if (path.endsWith(".json")) {
			path = path.substring(0, path.length() - ".json".length());
		}
		if (path.startsWith("models/")) {
			path = path.substring("models/".length());
		}
		try {
			return new ResourceLocation(namespace, "models/" + path + ".json");
		} catch (RuntimeException e) {
			return null;
		}
	}

	private static String resolveReference(String reference, Map<String, String> textures, Set<String> seen) {
		String value = reference;
		while (value != null && value.startsWith("#")) {
			String key = value.substring(1);
			if (!seen.add(key)) {
				return null;
			}
			value = textures.get(key);
		}
		return value;
	}

	private static ResourceLocation textureResource(String value) {
		if (value == null || value.isBlank()) {
			return null;
		}
		ResourceLocation id = ResourceLocation.tryParse(value.contains(":") ? value : "minecraft:" + value);
		if (id == null) {
			return null;
		}
		String path = id.getPath();
		if (path.endsWith(".png")) {
			path = path.substring(0, path.length() - ".png".length());
		}
		if (path.startsWith("textures/")) {
			path = path.substring("textures/".length());
		}
		try {
			return new ResourceLocation(id.getNamespace(), "textures/" + path + ".png");
		} catch (RuntimeException e) {
			return null;
		}
	}

	private static String zipPath(ResourceLocation texture) {
		String path = texture.getPath();
		if (path.startsWith("textures/")) {
			path = path.substring("textures/".length());
		}
		if (path.endsWith(".png")) {
			path = path.substring(0, path.length() - ".png".length());
		}
		return "textures/" + texture.getNamespace() + "/" + path + ".png";
	}

	private byte[] load(ResourceLocation location) {
		if (loaded.containsKey(location)) {
			return loaded.get(location);
		}
		byte[] bytes = null;
		try {
			var found = resources.getResource(location);
			if (found.isPresent()) {
				Resource resource = found.get();
				try (InputStream stream = resource.open()) {
					bytes = stream.readAllBytes();
				}
			}
		} catch (IOException | RuntimeException e) {
			RegistryExtractor.getLogger().debug("could not read {}: {}", location, e.toString());
		}
		loaded.put(location, bytes);
		return bytes;
	}

	private static boolean isString(JsonElement element) {
		return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isString();
	}

	private static JsonArray strings(List<String> values) {
		JsonArray array = new JsonArray();
		for (String value : values) {
			array.add(value);
		}
		return array;
	}
}
