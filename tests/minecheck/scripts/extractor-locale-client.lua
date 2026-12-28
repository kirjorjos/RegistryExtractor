-- The suite's locale+zip case: the task puts `fr_FR` in the locale request file, so the archive must
-- carry registry-fr_FR.json (not registry.json) beside mapping.json and the textures.
local MOD = "registry_extractor"
local WORLD = "extractor_locale"
local OUT_ZIP = "extractor-locale.zip"

if minecheck.client.clickGui("Proceed to main menu", 0, 1) then
  minecheck.expect(minecheck.waitFor(minecheck.client.isOnTitleScreen, 30), "dismissed the mod-loading screen")
end

if not minecheck.expect(minecheck.isModLoaded(MOD), MOD .. " is loaded") then
  minecheck.fail(MOD .. " is not loaded — is the extractor jar in the run's mods/ folder?")
end

local version = minecheck.minecraftVersion()
minecheck.log("minecheck reports Minecraft " .. tostring(version))
minecheck.expect(version == "__EXPECTED_VERSION__",
                  "running on Minecraft __EXPECTED_VERSION__, got " .. tostring(version))

if not minecheck.expect(minecheck.client.createWorld({ name = WORLD }), "created and joined the world") then
  minecheck.fail("createWorld failed")
end
minecheck.expect(minecheck.client.isInWorld(), "the client is in the world")

if not minecheck.expect(minecheck.client.typeText("extract " .. OUT_ZIP, "command"),
                        "typed the locale zip extraction command into the chat screen") then
  minecheck.fail("typeText had nothing to type into — is the chat screen opening?")
end
minecheck.client.press("enter")
minecheck.sleep(5)
minecheck.log("issued: /extract " .. OUT_ZIP .. " (locale request file present, via the chat input path)")

minecheck.client.leaveWorld(30)
minecheck.client.quit()
