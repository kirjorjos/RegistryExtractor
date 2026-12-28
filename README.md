# Registry Extractor

A Forge mod for Minecraft 1.19.2 that walks a running modpack's registries and dumps everything it can
observe about the loaded content into a JSON file, or a zip with that JSON, a texture mapping and the
textures themselves.

It is a data-extraction tool for development, not a gameplay mod. Its output feeds the [Unofficial
Integrated Dynamics Docs and Tools](https://github.com/kirjorjos/Unofficial-Integrated-Dynamics-Docs-and-Tools),
a TypeScript reimplementation of Integrated Dynamics' core logic that consumes it as typed game data.
Release jars are published per Minecraft line on the [releases
page](https://github.com/kirjorjos/RegistryExtractor/releases).

## What it extracts

The root object holds `metadata` plus one object per registry — `items`, `blocks`, `fluids` and `entities` —
each keyed by namespace and then path, so `minecraft:stone` ends up at `blocks.minecraft.stone`.

**Items** — display name, owning mod, backing block, max stack size, max damage, enchantable flag, furnace
burn time, FE container flag and capacity, fluid container flag and fluid, inventory size, tool tier and dig
speed, plantable flag/type/plant, tooltip lines, vanilla translation key, tags.

**Blocks** — name, mod, item, opaque flag, shearable flag, break/place/step sounds, plantable info, crop max
age, blockstate properties with their possible values, fluid, destroy speed, harvest tier inferred from the
`minecraft:needs_*_tool` tags, vanilla translation key, tags.

**Fluids** — name, mod, block, light level, density, temperature, viscosity, lighter-than-air, rarity, bucket
empty/fill/vaporize sounds, bucket item, vanilla translation key, tags. Flowing fluids are skipped so each fluid is reported once.

**Entities** — name, mod, category-derived `mob`/`animal`/`player` flags, registry id, width, height, max
health, hurt and death sounds, shearable flag, vanilla translation key, tags, and the items the entity will eat (for animals).

**Recipe handlers** — a top-level `recipeHandlers` object keyed by handler type id (the recipe type id when
the handler has one, otherwise a deterministic mod-namespace and class-derived id such as
`commoncapabilities:vanilla_brewing_stand`). Each entry carries the sorted `blocks` that expose that
handler through the CommonCapabilities recipe-handler capability, and the handler's sorted, deduped
`recipes`: each record has a 0-based `id`, raw `inputs`/`outputs` (`items`/`fluids`/`energies` preserving
stack counts, NBT tags and matcher conditions; multi-alternative slots keep all entries under
`alternatives`), and `inputReuseable` slot-index arrays. Handlers are only read through the capability a
Machine Reader would use, so a run without CommonCapabilities writes `recipeHandlers: {}`. A handler that
throws or returns invalid data is skipped, with a warning in chat and the log.

## Usage

**This build requires JDK 17.** `gradle.properties` pins a local JDK 17, so `./gradlew` works without any
environment setup; change that line if your JDK 17 lives elsewhere.

```bash
./gradlew build      # jars land in build/libs
```

Then run the mod in a client that is in a world, and use:

```
/extract ~/registry.json
```

The path is a greedy string, so spaces work without quoting. A leading `~` expands to the home directory, and
a path that resolves to a directory gets `registry.json` appended. The result is reported in chat as
`Wrote to: <absolute path>`. It needs a player in a world, so it cannot be run from the server console.

A path ending in `.zip` writes a zip instead: `registry.json` (or one `registry-<locale>.json` per
requested locale), `mapping.json` mapping every registry id to the art files it uses, the raw PNGs under
`textures/<namespace>/<path>.png`, and inventory-rendered 64×64 item PNGs under
`icons/items/<namespace>/<path>.png`. `mapping.json` uses schema v2: item entries are objects with an
optional `icon` and a `textures` list, fluid entries are objects with a `tint` colour and a `textures` list.
Item textures follow the item's registered model location, parent chain and model overrides; item icons
are rendered through the game's GUI item renderer so flat sprites and 3D blocks look as they do in an
inventory; fluid textures and tints come from Forge's client fluid extensions. Entries with no data-driven
model, such as custom renderers or `minecraft:air`, omit the icon and may map to an empty texture list. A
consumer can read `mapping.json` and pull only the images it needs to render.

That writes the client's own language. A run that leaves `extractor-locales.txt` in the client's working
directory instead writes one `<name>-<locale>.json` per language code in it, resolving each entry's name
from the loaded mods' packaged lang files and marking entries a mod does not translate. The dispatch
workflow uses this for its `locale` input; [`docs/extraction-workflow.md`](docs/extraction-workflow.md)
documents the format.

## Testing

The lifecycle suite runs in this build through the published Minecheck Gradle plugin (`minecheck_version`
in `gradle.properties`):

```bash
export GITHUB_TOKEN="$(gh auth token)"   # resolves the plugin from GitHub Packages
./gradlew testForgeAll
```

`testForgeAll` downloads the pinned Minecheck harness jar into the client's mods folder, runs the JSON and
locale/zip extractions in a headless dev client under `src/forge/mod/run/client`, and finishes with
`validateExtractorOutput` against `tests/golden/extractor-test.json`. `testForgeSuite` and `testForgeLocale`
run the two client legs by themselves.

## License

[GPLv3](LICENSE.txt). Author: kirjorjos.
