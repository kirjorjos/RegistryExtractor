# Manual extraction run

`Extract registry` (`.github/workflows/extract-registry.yml`) runs the extractor in a headless client on
this branch's Minecraft version, loads the Integrated mods it is asked for, writes the registry JSON, and
either uploads it as a run artifact or commits it into the repository that consumes it. It exists because
the JSON changes with the mod set: the suite's golden is one vanilla-shaped run, and refreshing the docs'
copy should not need a local Prism instance.

It is a tool, not a check. It only runs on `workflow_dispatch`, nothing in CI validates it, and it is
repo-owned: `kirjorjos/ci` syncs the checks a pull request runs and has no template for this.

The workflow lives on the single Stonecutter tree's `development` and `main` branches, so the Actions
sidebar lists it for the default branch and "Run workflow" needs no branch switching to appear. A
dispatch still runs the copy on the branch you pick, so the branch selector decides which tree's
extractor, harness and mods are used.

## Inputs

| Input | Default | Meaning |
|---|---|---|
| `minecraft_version` | this tree | Which version to extract for. Empty uses this tree's `minecraft_version`; a named version must be a node in `versions.json` and match the active build. |
| `mods` | `all` | `all` (the whole suite), `vanilla` (the extractor alone), or a comma-separated subset — see below |
| `locale` | — | Empty keeps today's single extraction. `all` resolves the thirty site locales, or name a comma-separated list of language codes (`cs_CZ,fr_FR`, or any code the loaded mods ship) — see [Locales](#locales-and-the-artifact-format) |
| `output_file` | `extractor-registry.json` | File the extraction writes in the run dir. End it in `.zip` to package the registry JSON with `mapping.json`, item icons and the item/fluid textures — see [Zip export](#zip-export-and-textures) |
| `mode` | `artifact` | `artifact` uploads the file; `commit` writes it into the target repository |
| `output_path` | — | Required for `commit`: the file's path inside the target repository, which must already exist there |
| `target_repo` | `kirjorjos/Unofficial-Integrated-Dynamics-Docs-and-Tools` | `owner/name` a commit writes to |
| `target_ref` | `main` | Branch in the target repository the commit lands on |

## The mod selection

`tests/minecheck/integrated-suite.txt` is the list a selection is validated against, so a slug that is
not an Integrated mod this repository knows fails the run instead of extracting a vanilla registry.

- `all` (default) — every mod in that file.
- `vanilla` — none of them; useful for a baseline registry.
- `integrated-dynamics,integrated-terminals` — any subset of the file.

CyclopsCore and CommonCapabilities are libraries rather than suite members, and every Integrated mod
declares them, so `fetch-mods.sh` adds them whenever the selection is not vanilla. Versions are the newest
build each CyclopsMC package publishes for this tree's Minecraft: the point is what the mods say today.
`mods.txt` in the artifact records the versions the run actually loaded, so a regeneration can be traced
back to them.

The jars are the `-deobf` artifacts from the CyclopsMC GitHub Packages maven, not the launcher jars from
Modrinth. The harness boots a development client, which runs Mojang mapping names, while a launcher jar is
remapped into Forge's production namespace: loading one there fails during mod construction with
`NoSuchMethodError` on `m_`-prefixed methods. The deobf artifact is the same mod in development names, so it
loads as-is. Reading it needs a token that can see the packages — the workflow grants its own
`GITHUB_TOKEN` `packages: read`.

Because the deobf artifact *is* the development view, libraries the published jar relocates into itself
are not inside it: the mod's build declares them on its own development classpath (`modLib`, e.g. re2j for
Integrated Dynamics). `fetch-mods.sh` writes those coordinates to `libs.txt` beside the jars and the run
puts them on the client classpath, since a library jar in `mods/` has no mod metadata and Forge skips it.

## What a run produces

The `registry-extraction-<minecraft>` artifact holds the extraction (`extractor-registry.json`, or the
file named by `output_file`), the resolved `mods.txt` and the client's `latest.log`. The upload
references `output_file` explicitly and includes the run dir's JSON and zip outputs, so a custom name
and its locale variants are not dropped just because they do not start with `extractor-`. The upload is
`if: always()`, so a failed extraction still leaves the log it is diagnosed from. With a `locale` input
the file set is one `extractor-registry-<locale>.json` per locale instead, and the artifact is named
`registry-extraction-<minecraft>-<locale>` (a list uses `+` between the codes).

A `mode: commit` run replaces `output_path` in `target_repo@target_ref` and pushes one commit,
`chore: update <output_path> for Minecraft <version>`. It refuses to create the file: the rule is that this
updates a registry the target repository already commits, so a path that does not exist there is a wrong
input. When the run produces exactly what is already committed, it reports that and commits nothing.
Because one commit replaces one file, commit mode needs `locale` empty or a single code; a list or `all`
is refused (dispatch once per locale instead).

Committing needs the `EXTRACTION_TOKEN` secret — a fine-grained token with `contents: write` on the target
repository only — because the workflow's own token can read this repository and nothing else. Artifact mode
needs no secret.

## Running it locally

```bash
export GITHUB_TOKEN="$(gh auth token)" \
tests/minecheck/fetch-mods.sh --select all --dest build/extraction/mods
MODS_EXTRA_DIR=build/extraction/mods \
SCRIPT=extract-registry.lua \
REPORT_DIR=build/extraction/run \
tests/minecheck/run.sh
```

The result lands at `build/extraction/run/client/extractor-registry.json`. Set `LOCALES=fr_FR` (or
`LOCALES=all`, or a comma-separated list) to write per-locale files instead; `run.sh` puts the codes in
`extractor-locales.txt` in the client's run dir, which is what the extractor reads. JDK 17 is required. `run.sh`
resolves the Minecheck harness itself: `MINECHECK_DIR` when set, a `../Minecheck` checkout, or a clone of
the branch's `<version>/v<min>` tag. It also builds the extractor with this tree's Gradle build, which
resolves the Minecheck Gradle plugin from GitHub Packages, so keep `GITHUB_TOKEN` exported for the run as
well as the mod fetch. The suite itself is `./gradlew testForgeAll` in this build; see the README.

`run.sh` also checks the result, so a client that exits cleanly without writing the file still fails: the
file has to exist and, when `jq` is available, carry the `metadata`/`items`/`blocks`/`fluids`/`entities`/
`recipeHandlers` roots. A `.zip` run is checked for schema-v2 `mapping.json`, mapped textures, 64×64 item icons and PNG
signatures, and for its `registry.json` or per-locale `registry-<locale>.json` members. A `mods/` folder is shared between runs,
so the previous run's mod set is removed before the new jars are copied in. A locale run is checked per
locale, as described under [What the run checks](#what-the-run-checks).

## Zip export and textures

An output path ending in `.zip` writes an archive instead of a bare JSON file:

| Member | Meaning |
|---|---|
| `registry.json` | The same pretty, sorted extraction JSON a plain `.json` output writes, byte for byte. With `locale` set, one `registry-<locale>.json` per requested locale replaces it. |
| `mapping.json` | Schema v2: `{ "schemaVersion": 2, "items": { "<namespace>:<path>": { "icon": "icons/items/...", "textures": ["textures/..."] } }, "fluids": { "<namespace>:<path>": { "tint": "#RRGGBB", "textures": ["textures/..."] } } }`. Keys are the same ids as the registry JSON; entries with no resolvable texture map to an empty list, and an item with no renderable model omits `icon`. |
| `textures/<namespace>/<path>.png` | The raw PNGs from the loaded resource packs, stored once per texture. Item models use the item's registered model location (falling back to `models/item/<path>.json`), follow parent chains and resolved texture variables, and include the models referenced by `overrides`; fluid textures come from Forge's client fluid extensions (still, flowing and overlay). Items with no data-driven model, such as a custom renderer, map to an empty list. |
| `icons/items/<namespace>/<path>.png` | Transparent 64×64 inventory-rendered item icons: the game's GUI item renderer draws flat sprites, 3D block models, layers and overrides with a transparent background. Items with no renderable model (such as `minecraft:air`) omit the icon and the consumer falls back to its missing-texture art. Fluid entries also carry the hex `tint` colour so raw grayscale fluid textures can be tinted by the consumer. |

The mapping is the index: a consumer pulls only the texture files named for the entries it renders, rather
than unpacking the whole archive. Entries are sorted by id and zip members by path with a fixed timestamp,
so the same inputs produce the same archive. The local command uses the same split:

```bash
/extract ~/registry.zip   # registry.json + mapping.json + textures/
/extract ~/registry.json  # unchanged JSON-only output
```

## Locales and the artifact format

With `locale` empty, a run is the suite's: one `extractor-registry.json` with `schemaVersion` `"3"`,
the shape the golden pins, named after the client's own language and carrying no locale metadata. Asking
for locales writes one file per locale instead, with `schemaVersion` `"3"` as well: the extraction runs once and
each locale is resolved from the `translationKey` every entry already carries and the loaded mods'
packaged `assets/<namespace>/lang/<code>.json` files, so adding a language costs no second client boot.

### Locale codes

The input and the artifact use the docs site's codes; the language file is the same code lowercased.
`all` expands to the thirty site locales: `af_ZA`, `ar_SA`, `ca_ES`, `cs_CZ`, `da_DK`, `de_DE`, `el_GR`,
`en_US`, `es_ES`, `fi_FI`, `fr_FR`, `he_IL`, `hu_HU`, `it_IT`, `ja_JP`, `ko_KR`, `nl_NL`, `no_NO`, `pl_PL`,
`pt_BR`, `pt_PT`, `ro_RO`, `ru_RU`, `sr_SP`, `sv_SE`, `tr_TR`, `uk_UA`, `vi_VN`, `zh_CN`, `zh_TW`. Any
other language code a loaded mod ships a lang file for is accepted too; an unresolved code produces a
file whose entries are marked `translated: false`.

| Docs | Minecraft language file |
|---|---|
| `cs_CZ` | `assets/<namespace>/lang/cs_cz.json` |
| `en_US` | `assets/<namespace>/lang/en_us.json` |
| `fr_FR` | `assets/<namespace>/lang/fr_fr.json` |
| `ja_JP` | `assets/<namespace>/lang/ja_jp.json` |
| `zh_CN` | `assets/<namespace>/lang/zh_cn.json` |

`metadata.locale` is the docs code and `metadata.minecraftLocale` the language file code, so a consumer
never has to guess which convention it is reading.

### A locale artifact

`metadata` adds three fields to the ones the extraction already writes:

| Field | Meaning |
|---|---|
| `locale` | The docs code this file was resolved for. |
| `minecraftLocale` | The language file code (`fr_fr`) the names came from. |
| `mods` | `[{id, name, version}]` for every loaded mod, sorted by id: the builds that produced the file, carried inside it. |

The roots are the same four namespace-keyed objects (`items`, `blocks`, `fluids`, `entities`), plus the
locale-independent `recipeHandlers` root copied unchanged from the plain extraction. Per entry:

| Field | Meaning |
|---|---|
| `name` | The entry's name in this locale, or `null` when the mod ships no translation for its `translationKey`. |
| `translated` | `false` when `name` is `null` for that reason. The site shows nothing rather than the key text or the English name. |
| `translationKey` | The key `name` was resolved from. |
| `modName` | The owning mod's display name, on every kind (entities also keep it as `mod`). |
| `tooltip` | Items only, and only in the `en_US` file: a tooltip is a rendered string, not a key, so any other locale reports `null` rather than English text. |
| others | Unchanged from the extraction (`mod`, per-kind fields, tags, …). |

So a per-locale file carries everything the site reads for `registry.<kind>.<namespace>.<path>.name`,
`.modName` and `.tooltip`, and an entry upstream does not translate is marked rather than falling back
to English. Copying `extractor-registry-<locale>.json` into the docs as
`src/lib/i18n/lang/<locale>/registry.json` is the whole import.

### What the run checks

A locale run fails when it wrote no file for a requested locale or when that file's `metadata.locale` is
not the code that was asked for; a locale that resolves zero names is reported as a warning rather than
a failure because arbitrary codes are accepted. A locale `.zip` instead carries `registry-<locale>.json`
inside the archive and is checked the same way; the suite covers this with a `fr_FR` zip run in CI. The
`en_US`-only file still has to carry all six roots, as before. The checks that need `jq` are skipped,
with the rest of `run.sh`'s, when it is not installed.

## Recipe handlers

Schema v3 always includes a top-level `recipeHandlers` object, even when it is `{}`. Handlers are found by
querying the CommonCapabilities recipe-handler capability on loaded blocks and block entities — the same
path a Machine Reader uses — so a vanilla run (no CommonCapabilities) writes an empty object and a run
with the Integrated mods exports their handlers. Keys are recipe type registry ids (`minecraft:crafting`,
`integrateddynamics:squeezer`, …) for recipe-type handlers, or a deterministic namespace/class-derived
fallback such as `commoncapabilities:vanilla_brewing_stand`. Each entry has a sorted `blocks` list and a
sorted, deduped `recipes` list. A recipe has a 0-based `id`, `inputs`/`outputs` objects with `items`,
`fluids` and `energies` arrays, and an `inputReuseable` object of reusable input slot indices. Item and
fluid entries keep `id`, `count`/`amount`, NBT under `tag` and matcher `condition`; slots with several
alternatives keep all of them in an `alternatives` array (tag-based slots may also carry `keys` and
`quantity`). A handler that throws or returns invalid data is skipped and reported as a warning in chat
and the log; the rest of the extraction still succeeds. Per-locale files pass this root through
automatically, with no translated fields inserted.

## Limits

- **Forge only.** The harness boots a Forge client, so a branch that also builds for Fabric is not
  exercised here; the suite has the same limit.
- **No pinning.** Mods are resolved to the newest matching build each run. `mods.txt` records what was
  used, which is what a reproducibility question needs answered, but two runs a week apart can differ.
- **A client run needs a world.** The script creates one (`extractor_registry`) and joins it, so a run is
  a few minutes of headless client, not a server-console command.
- **Texture coverage is data-driven.** Item textures come from the item's registered model location, its
  parent chain and `overrides` models; a custom renderer with no model JSON can still map to an empty
  list.
