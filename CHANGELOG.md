# Changelog

## Added
- `recipeHandlers` in extraction JSON: handlers discovered through the CommonCapabilities recipe-handler capability, with sorted block lists and sorted, deduped recipes carrying raw ingredients and reusable slot indices. Handlers that fail are skipped and warned in chat.

## Changed
- Extraction schema is now v3 for plain, locale and zip outputs; locale files pass `recipeHandlers` through unchanged.
- Validator, Minecheck assertions, docs and the golden were updated for schema v3 and `recipeHandlers`.
- The Forge lifecycle suite now runs through the published Minecheck Gradle plugin (`minecheck_version` pinned to 8.2.0), using the namespaced `minecheck.client` Lua API and a refreshed Forge 43.5.0 golden.

<!--
Pending release notes. Write the entries for the *next* release below this comment.

The release workflow copies everything after the title and this comment into the GitHub Release
body, and aborts the release if there is nothing there. Once the release is published it resets
this file back to this header on the development branch — published notes live in the GitHub
Release, so this file never accumulates version sections.

Suggested shape, delete what you do not use:

## Added
-

## Changed
-

## Fixed
-
-->
