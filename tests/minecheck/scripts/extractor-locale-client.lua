-- The suite's locale+zip case: run.sh puts `fr_FR` in the locale request file, so the archive must
-- carry registry-fr_FR.json (not registry.json) beside mapping.json and the textures.
local MOD = "registry_extractor"
local WORLD = "extractor_locale"
local OUT_ZIP = "extractor-locale.zip"

if minecheck.clickGui("Proceed to main menu", 0, 1) then
  minecheck.expect(minecheck.waitFor(minecheck.isOnTitleScreen, 30), "dismissed the mod-loading screen")
end

if not minecheck.expect(minecheck.isModLoaded(MOD), MOD .. " is loaded") then
  minecheck.fail(MOD .. " is not loaded — is the extractor jar in the run's mods/ folder?")
end

local version = minecheck.minecraftVersion()
minecheck.log("minecheck reports Minecraft " .. tostring(version))
minecheck.expect(version == "__EXPECTED_VERSION__",
                  "running on Minecraft __EXPECTED_VERSION__, got " .. tostring(version))

if not minecheck.expect(minecheck.createWorld({ name = WORLD }), "created and joined the world") then
  minecheck.fail("createWorld failed")
end
minecheck.expect(minecheck.isInWorld(), "the client is in the world")

minecheck.runCommand("extract " .. OUT_ZIP)
minecheck.sleep(5)
minecheck.log("issued: /extract " .. OUT_ZIP .. " (locale request file present)")

minecheck.leaveWorld(30)
minecheck.quit()
