package com.kirjorjos.registryextractor;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NumericTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.common.util.LazyOptional;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.registries.ForgeRegistries;

/**
 * Exports the recipes reachable through the CommonCapabilities recipe-handler capability.
 *
 * <p>The types live in CyclopsMC mods that are not compile dependencies of this repository, so the
 * capability and its recipe API are accessed reflectively. Only handlers resolved through a block
 * or block entity are included: these are the same handlers the Machine Reader reads in game, and a
 * run without CommonCapabilities (the vanilla suite) produces an empty {@code recipeHandlers} root.
 */
public final class ExtractRecipeHandlers {
	private static final String COMPONENT_CLASS =
			"org.cyclops.commoncapabilities.api.ingredient.IngredientComponent";
	private static final String ALTERNATIVES_CLASS =
			"org.cyclops.commoncapabilities.api.capability.recipehandler.IPrototypedIngredientAlternatives";
	private static final String DEFINITION_CLASS =
			"org.cyclops.commoncapabilities.api.capability.recipehandler.IRecipeDefinition";
	private static final String BLOCK_CAPABILITIES_CLASS =
			"org.cyclops.commoncapabilities.api.capability.block.BlockCapabilities";

	private ExtractRecipeHandlers() {}

	public static JsonObject extractRecipeHandlers(Entity player, List<String> warnings) {
		JsonObject result = new JsonObject();
		Object capability = recipeHandlerCapability();
		if (capability == null) {
			return result;
		}

		Class<?> componentClass;
		Object itemComponent;
		Object fluidComponent;
		Object energyComponent;
		try {
			componentClass = Class.forName(COMPONENT_CLASS);
			itemComponent = staticField(componentClass, "ITEMSTACK");
			fluidComponent = staticField(componentClass, "FLUIDSTACK");
			energyComponent = staticField(componentClass, "ENERGY");
		} catch (ReflectiveOperationException | LinkageError e) {
			RegistryExtractor.getLogger().debug("recipe handler components unavailable: {}", e.toString());
			return result;
		}

		Level level = player.level;
		BlockPos pos = BlockPos.ZERO;
		List<Block> blocks = new ArrayList<>(ForgeRegistries.BLOCKS.getValues());
		blocks.sort(Comparator.comparing(block -> {
			ResourceLocation id = ForgeRegistries.BLOCKS.getKey(block);
			return id == null ? "" : id.toString();
		}));

		Map<String, TreeSet<String>> blocksByHandler = new TreeMap<>();
		Map<String, Object> handlerByKey = new HashMap<>();
		Set<String> failed = new HashSet<>();
		for (Block block : blocks) {
			ResourceLocation id = ForgeRegistries.BLOCKS.getKey(block);
			if (id == null) {
				continue;
			}
			Object handler = null;
			try {
				handler = findHandler(block, level, pos, capability);
			} catch (RuntimeException | LinkageError e) {
				RegistryExtractor.getLogger().debug("recipe handler lookup failed for {}: {}",
						id, e.toString());
			}
			if (handler == null) {
				continue;
			}
			String key = handlerKey(handler);
			if (failed.contains(key)) {
				continue;
			}
			blocksByHandler.computeIfAbsent(key, ignored -> new TreeSet<>()).add(id.toString());
			handlerByKey.putIfAbsent(key, handler);
		}

		for (Map.Entry<String, TreeSet<String>> entry : blocksByHandler.entrySet()) {
			String key = entry.getKey();
			try {
				JsonArray recipes = extractRecipes(handlerByKey.get(key), componentClass,
						itemComponent, fluidComponent, energyComponent);
				JsonObject handlerJson = new JsonObject();
				JsonArray blockIds = new JsonArray();
				entry.getValue().forEach(blockIds::add);
				handlerJson.add("blocks", blockIds);
				handlerJson.add("recipes", recipes);
				result.add(key, handlerJson);
			} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
				failed.add(key);
				String message = "recipe handler " + key + " skipped: " + describe(e);
				RegistryExtractor.getLogger().warn(message);
				warnings.add(message);
			}
		}
		return result;
	}

	private static Object findHandler(Block block, Level level, BlockPos pos, Object capability) {
		BlockState state = block.defaultBlockState();
		if (block instanceof EntityBlock entityBlock) {
			BlockEntity blockEntity = entityBlock.newBlockEntity(pos, state);
			if (blockEntity != null) {
				blockEntity.setLevel(level);
				@SuppressWarnings({"rawtypes", "unchecked"})
				LazyOptional<?> optional =
						blockEntity.getCapability((Capability) capability, null);
				Object handler = unwrap(optional);
				if (handler != null) {
					return handler;
				}
			}
		}
		return blockCapability(state, level, pos, capability);
	}

	private static Object blockCapability(BlockState state, BlockGetter level, BlockPos pos,
			Object capability) {
		try {
			Class<?> capabilitiesClass = Class.forName(BLOCK_CAPABILITIES_CLASS);
			Object instance = capabilitiesClass.getMethod("getInstance").invoke(null);
			Method getCapability = capabilitiesClass.getMethod("getCapability",
					BlockState.class, Capability.class, BlockGetter.class, BlockPos.class,
					Direction.class);
			return unwrap(getCapability.invoke(instance, state, capability, level, pos, null));
		} catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
			RegistryExtractor.getLogger().debug("block recipe handler lookup failed: {}",
					e.toString());
			return null;
		}
	}

	private static Object recipeHandlerCapability() {
		Object capability = staticFieldOrNull(
				"org.cyclops.integrateddynamics.Capabilities", "RECIPE_HANDLER");
		if (capability == null) {
			capability = staticFieldOrNull(
					"org.cyclops.commoncapabilities.capability.recipehandler.RecipeHandlerConfig",
					"CAPABILITY");
		}
		return capability;
	}

	private static Object unwrap(Object lazyOptional) {
		if (lazyOptional instanceof LazyOptional<?> optional) {
			return optional.isPresent() ? optional.orElse(null) : null;
		}
		return null;
	}

	/**
	 * The handler's stable key: its recipe type registry id for recipe-type handlers, otherwise a
	 * namespace and snake-cased class name derived from the implementation class.
	 */
	private static String handlerKey(Object handler) {
		String recipeTypeKey = recipeTypeKey(handler);
		if (recipeTypeKey != null) {
			return recipeTypeKey;
		}
		Class<?> type = handler.getClass();
		String simple = type.getSimpleName();
		if (simple.endsWith("RecipeHandler")) {
			simple = simple.substring(0, simple.length() - "RecipeHandler".length());
		}
		return handlerNamespace(type) + ":" + snakeCase(simple);
	}

	private static String recipeTypeKey(Object handler) {
		Class<?> type = handler.getClass();
		while (type != null && type != Object.class) {
			try {
				Field field = type.getDeclaredField("recipeType");
				if (RecipeType.class.isAssignableFrom(field.getType())) {
					field.setAccessible(true);
					Object value = field.get(handler);
					if (value instanceof RecipeType<?> recipeType) {
						ResourceLocation id = ForgeRegistries.RECIPE_TYPES.getKey(recipeType);
						if (id != null) {
							return id.toString();
						}
					}
				}
			} catch (ReflectiveOperationException | RuntimeException ignored) {
				// Keep walking: another superclass or the class-name fallback can still name it.
			}
			type = type.getSuperclass();
		}
		return null;
	}

	private static String handlerNamespace(Class<?> type) {
		String pkg = type.getPackageName();
		if (pkg.startsWith("net.minecraft")) {
			return "minecraft";
		}
		String[] segments = pkg.split("\\.");
		for (int i = 0; i + 1 < segments.length; i++) {
			if ("cyclops".equals(segments[i])) {
				return segments[i + 1];
			}
		}
		String[] modIds = ModList.get().getMods().stream()
				.map(mod -> mod.getModId().toLowerCase(Locale.ROOT))
				.sorted(Comparator.comparingInt(String::length).reversed())
				.toArray(String[]::new);
		for (String modId : modIds) {
			if (pkg.equals(modId) || pkg.startsWith(modId + ".")
					|| pkg.contains("." + modId + ".") || pkg.endsWith("." + modId)) {
				return modId;
			}
		}
		return segments.length == 0 ? "unknown" : segments[segments.length - 1];
	}

	private static String snakeCase(String name) {
		StringBuilder out = new StringBuilder();
		for (int i = 0; i < name.length(); i++) {
			char c = name.charAt(i);
			if (Character.isUpperCase(c)) {
				if (i > 0 && (Character.isLowerCase(name.charAt(i - 1))
						|| (i + 1 < name.length() && Character.isLowerCase(name.charAt(i + 1))))) {
					out.append('_');
				}
				out.append(Character.toLowerCase(c));
			} else if (Character.isLetterOrDigit(c)) {
				out.append(Character.toLowerCase(c));
			} else if (out.length() > 0 && out.charAt(out.length() - 1) != '_') {
				out.append('_');
			}
		}
		return out.toString();
	}

	private static JsonArray extractRecipes(Object handler, Class<?> componentClass,
			Object itemComponent, Object fluidComponent, Object energyComponent)
			throws ReflectiveOperationException {
		Object rawRecipes = invoke(handler, "getRecipes");
		if (!(rawRecipes instanceof Collection<?> recipes)) {
			throw new IllegalArgumentException("getRecipes did not return a collection");
		}
		Class<?> definitionClass = Class.forName(DEFINITION_CLASS);
		TreeMap<String, JsonObject> sorted = new TreeMap<>();
		for (Object recipe : recipes) {
			if (recipe == null) {
				throw new IllegalArgumentException("handler returned a null recipe");
			}
			JsonObject record = extractRecipe(recipe, definitionClass, componentClass,
					itemComponent, fluidComponent, energyComponent);
			sorted.putIfAbsent(JSONWriter.canonicalJson(record), record);
		}
		JsonArray result = new JsonArray();
		int id = 0;
		for (JsonObject record : sorted.values()) {
			JsonObject withId = record.deepCopy();
			withId.addProperty("id", id++);
			result.add(withId);
		}
		return result;
	}

	private static JsonObject extractRecipe(Object recipe, Class<?> definitionClass,
			Class<?> componentClass, Object itemComponent, Object fluidComponent,
			Object energyComponent) throws ReflectiveOperationException {
		Method getInputs = definitionClass.getMethod("getInputs", componentClass);
		Method isInputReusable =
				definitionClass.getMethod("isInputReusable", componentClass, int.class);
		Method getOutput = definitionClass.getMethod("getOutput");

		JsonObject inputs = new JsonObject();
		JsonObject inputReuseable = new JsonObject();
		JsonArray inputItems = new JsonArray();
		JsonArray inputFluids = new JsonArray();
		JsonArray inputEnergies = new JsonArray();
		JsonArray reuseItems = new JsonArray();
		JsonArray reuseFluids = new JsonArray();
		JsonArray reuseEnergies = new JsonArray();
		inputs.add("items", inputItems);
		inputs.add("fluids", inputFluids);
		inputs.add("energies", inputEnergies);
		inputReuseable.add("items", reuseItems);
		inputReuseable.add("fluids", reuseFluids);
		inputReuseable.add("energies", reuseEnergies);

		collectInputs(recipe, getInputs, isInputReusable, itemComponent, "items",
				inputItems, reuseItems);
		collectInputs(recipe, getInputs, isInputReusable, fluidComponent, "fluids",
				inputFluids, reuseFluids);
		collectInputs(recipe, getInputs, isInputReusable, energyComponent, "energies",
				inputEnergies, reuseEnergies);

		JsonObject outputs = new JsonObject();
		JsonArray outputItems = new JsonArray();
		JsonArray outputFluids = new JsonArray();
		JsonArray outputEnergies = new JsonArray();
		outputs.add("items", outputItems);
		outputs.add("fluids", outputFluids);
		outputs.add("energies", outputEnergies);
		Object output = getOutput.invoke(recipe);
		if (output != null) {
			collectOutputs(output, itemComponent, "items", outputItems);
			collectOutputs(output, fluidComponent, "fluids", outputFluids);
			collectOutputs(output, energyComponent, "energies", outputEnergies);
		}

		JsonObject record = new JsonObject();
		record.add("inputs", inputs);
		record.add("outputs", outputs);
		record.add("inputReuseable", inputReuseable);
		return record;
	}

	private static void collectInputs(Object recipe, Method getInputs, Method isInputReusable,
			Object component, String kind, JsonArray target, JsonArray reuseTarget)
			throws ReflectiveOperationException {
		Object raw = getInputs.invoke(recipe, component);
		if (!(raw instanceof List<?> slots)) {
			return;
		}
		for (int index = 0; index < slots.size(); index++) {
			Object alternatives = slots.get(index);
			if (alternatives != null) {
				JsonObject slot = slotJson(alternatives, kind, true);
				if (slot != null) {
					target.add(slot);
				}
			}
			Object reusable = isInputReusable.invoke(recipe, component, index);
			if (Boolean.TRUE.equals(reusable)) {
				reuseTarget.add(index);
			}
		}
	}

	private static void collectOutputs(Object output, Object component, String kind,
			JsonArray target) throws ReflectiveOperationException {
		Object raw = invoke(output, "getInstances", component);
		if (!(raw instanceof List<?> instances)) {
			return;
		}
		for (Object instance : instances) {
			if (instance == null) {
				continue;
			}
			JsonObject entry = rawEntry(kind, instance, null, false);
			if (entry != null) {
				target.add(entry);
			}
		}
	}

	private static JsonObject slotJson(Object alternatives, String kind, boolean includeCondition)
			throws ReflectiveOperationException {
		Object rawAlternatives = invoke(alternatives, "getAlternatives");
		if (!(rawAlternatives instanceof Collection<?> collection)) {
			throw new IllegalArgumentException("alternatives did not return a collection");
		}
		List<JsonObject> entries = new ArrayList<>();
		for (Object alternative : collection) {
			if (alternative == null) {
				continue;
			}
			Object prototype = invoke(alternative, "getPrototype");
			Object condition = invoke(alternative, "getCondition");
			JsonObject entry = rawEntry(kind, prototype, condition, includeCondition);
			if (entry != null) {
				entries.add(entry);
			}
		}
		if (entries.isEmpty()) {
			return null;
		}
		entries.sort(Comparator.comparing(JSONWriter::canonicalJson));
		List<JsonObject> unique = new ArrayList<>();
		String previous = null;
		for (JsonObject entry : entries) {
			String canonical = JSONWriter.canonicalJson(entry);
			if (!canonical.equals(previous)) {
				unique.add(entry);
				previous = canonical;
			}
		}
		JsonObject result = unique.get(0).deepCopy();
		if (unique.size() > 1) {
			JsonArray array = new JsonArray();
			unique.forEach(array::add);
			result.add("alternatives", array);
		}
		addTagMetadata(result, alternatives);
		return result;
	}

	private static JsonObject rawEntry(String kind, Object prototype, Object condition,
			boolean includeCondition) {
		switch (kind) {
			case "items": {
				if (!(prototype instanceof ItemStack stack)) {
					throw new IllegalArgumentException("expected an ItemStack prototype");
				}
				if (stack.isEmpty()) {
					return null;
				}
				JsonObject entry = new JsonObject();
				ResourceLocation id = ForgeRegistries.ITEMS.getKey(stack.getItem());
				entry.addProperty("id", id == null ? "minecraft:air" : id.toString());
				entry.addProperty("count", stack.getCount());
				addCondition(entry, condition, includeCondition);
				addNbt(entry, stack.getTag());
				return entry;
			}
			case "fluids": {
				if (!(prototype instanceof FluidStack stack)) {
					throw new IllegalArgumentException("expected a FluidStack prototype");
				}
				if (stack.isEmpty()) {
					return null;
				}
				JsonObject entry = new JsonObject();
				ResourceLocation id = ForgeRegistries.FLUIDS.getKey(stack.getFluid());
				entry.addProperty("id", id == null ? "minecraft:empty" : id.toString());
				entry.addProperty("amount", stack.getAmount());
				addCondition(entry, condition, includeCondition);
				addNbt(entry, stack.getTag());
				return entry;
			}
			case "energies": {
				if (!(prototype instanceof Number value)) {
					throw new IllegalArgumentException("expected a numeric energy prototype");
				}
				JsonObject entry = new JsonObject();
				entry.addProperty("value", value.longValue());
				addCondition(entry, condition, includeCondition);
				return entry;
			}
			default:
				throw new IllegalArgumentException("unknown ingredient kind " + kind);
		}
	}

	private static void addCondition(JsonObject entry, Object condition, boolean includeCondition) {
		if (!includeCondition || condition == null) {
			return;
		}
		if (condition instanceof Number number) {
			entry.addProperty("condition", number.intValue());
		} else if (condition instanceof Boolean bool) {
			entry.addProperty("condition", bool);
		} else {
			entry.addProperty("condition", condition.toString());
		}
	}

	private static void addNbt(JsonObject entry, CompoundTag tag) {
		if (tag != null && !tag.isEmpty()) {
			entry.add("tag", tagToJson(tag));
		}
	}

	private static void addTagMetadata(JsonObject entry, Object alternatives) {
		Object keys = invokeOptional(alternatives, "getKeys");
		if (keys instanceof Collection<?> collection && !collection.isEmpty()) {
			JsonArray array = new JsonArray();
			for (Object key : collection) {
				if (key != null) {
					array.add(key.toString());
				}
			}
			if (array.size() > 0) {
				entry.add("keys", array);
			}
		}
		Object quantity = invokeOptional(alternatives, "getQuantity");
		if (quantity instanceof Number number) {
			entry.addProperty("quantity", number.longValue());
		}
	}

	private static JsonElement tagToJson(Tag tag) {
		if (tag instanceof CompoundTag compound) {
			JsonObject object = new JsonObject();
			String[] keys = compound.getAllKeys().toArray(String[]::new);
			java.util.Arrays.sort(keys);
			for (String key : keys) {
				JsonElement value = tagToJson(compound.get(key));
				if (value != null) {
					object.add(key, value);
				}
			}
			return object;
		}
		if (tag instanceof ListTag list) {
			JsonArray array = new JsonArray();
			for (Tag child : list) {
				JsonElement value = tagToJson(child);
				if (value != null) {
					array.add(value);
				}
			}
			return array;
		}
		if (tag instanceof ByteArrayTag bytes) {
			JsonArray array = new JsonArray();
			for (byte value : bytes.getAsByteArray()) {
				array.add(value);
			}
			return array;
		}
		if (tag instanceof IntArrayTag ints) {
			JsonArray array = new JsonArray();
			for (int value : ints.getAsIntArray()) {
				array.add(value);
			}
			return array;
		}
		if (tag instanceof LongArrayTag longs) {
			JsonArray array = new JsonArray();
			for (long value : longs.getAsLongArray()) {
				array.add(value);
			}
			return array;
		}
		if (tag instanceof NumericTag number) {
			return new JsonPrimitive(number.getAsNumber());
		}
		if (tag instanceof StringTag string) {
			return new JsonPrimitive(string.getAsString());
		}
		return new JsonPrimitive(tag.toString());
	}

	private static Object invoke(Object target, String name, Object... args)
			throws ReflectiveOperationException {
		Class<?> type = target.getClass();
		for (Method method : type.getMethods()) {
			if (method.getName().equals(name) && method.getParameterCount() == args.length) {
				method.setAccessible(true);
				return method.invoke(target, args);
			}
		}
		throw new NoSuchMethodException(type.getName() + "." + name);
	}

	private static Object invokeOptional(Object target, String name) {
		try {
			return invoke(target, name);
		} catch (ReflectiveOperationException | RuntimeException ignored) {
			return null;
		}
	}

	private static Object staticField(Class<?> type, String name) throws ReflectiveOperationException {
		Field field = type.getField(name);
		field.setAccessible(true);
		return field.get(null);
	}

	private static Object staticFieldOrNull(String className, String fieldName) {
		try {
			return staticField(Class.forName(className), fieldName);
		} catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
			return null;
		}
	}

	private static String describe(Throwable error) {
		Throwable cause = error;
		if (error instanceof ReflectiveOperationException
				&& error.getCause() instanceof RuntimeException runtime) {
			cause = runtime;
		}
		String message = cause.getMessage();
		return cause.getClass().getSimpleName() + (message == null ? "" : ": " + message);
	}
}
