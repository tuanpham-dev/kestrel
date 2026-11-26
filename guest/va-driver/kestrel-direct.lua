-- /etc/mpv/scripts/kestrel-direct.lua (kestrel-session): a video Android decodes (through
-- Kestrel's VA-API driver) goes to the dmabuf-wayland output, which hands the decoder's buffers to
-- the compositor as they are (no copy, no GPU work: 4K60 without dropped frames). Chosen before the
-- decoder opens: switching the output later reopens the decoder mid-stream, which AV1 cannot
-- survive (no sequence header until the next key frame), and an mpv.conf auto profile keyed on
-- hwdec-current flipped on the reopen and looped between outputs. A vo the user chose is left
-- alone, and so is hwdec other than vaapi.
local direct = "dmabuf-wayland"
local chosen = mp.get_property("vo", "")

-- hardware decoding through Kestrel's driver, unless hwdec was set on the command line or in the
-- mpv.conf in effect (a script, not /etc/mpv/mpv.conf, which distributions' mpv packages own)
local function hwdec_set_by_user()
    if mp.get_property_native("option-info/hwdec/set-from-commandline") then return true end
    local f = mp.find_config_file("mpv.conf")
    local h = f and io.open(f, "r")
    if not h then return false end
    for line in h:lines() do
        if line:match("^%s*hwdec%s*=") then h:close(); return true end
    end
    h:close()
    return false
end
if not hwdec_set_by_user() then mp.set_property("hwdec", "vaapi") end

-- what the driver decodes: VP9 profile 0, H.264 (8-bit), HEVC Main, AV1 Main 8-bit
local function android_decodes(t)
    local c, p = t.codec or "", (t["codec-profile"] or ""):lower()
    if p:find("10") or p:find("12") or p:find("4:4:4") or p:find("4:2:2") then return false end
    if c == "vp9" then return p == "" or p:find("profile 0") ~= nil end
    if c == "hevc" then return p == "" or p == "main" end
    if c == "av1" then return p == "" or p == "main" end
    return c == "h264"
end

local set_by_us = false
mp.add_hook("on_preloaded", 50, function()
    if chosen ~= "" then return end
    local vo = ""
    -- the direct output bypasses video filters and shaders: only without them
    if mp.get_property("hwdec", "") == "vaapi" and #mp.get_property_native("vf", {}) == 0
        and #mp.get_property_native("glsl-shaders", {}) == 0 then
        -- the video mpv is about to pick (none is selected yet here): --vid, else the default
        -- track, else the first
        local want = mp.get_property_native("options/vid")
        local pick
        for _, t in ipairs(mp.get_property_native("track-list", {})) do
            if t.type == "video" and not t.image then
                if type(want) == "number" then
                    if t.id == want then pick = t end
                elseif not pick or (t.default and not pick.default) then pick = t end
            end
        end
        if pick and android_decodes(pick) then vo = direct end
    end
    -- leave a vo alone unless this script set it
    if vo == direct or set_by_us then
        if mp.get_property("vo", "") ~= vo then mp.set_property("vo", vo) end
        set_by_us = vo == direct
    end
end)

-- the decoder fell back to software after all (a profile the hardware path refuses, such as
-- 10-bit, which the track list does not tell before decoding): the usual output again, and a seek
-- to where playback is, so the decoder starts over from a key frame rather than mid-stream
local switched = false
mp.register_event("start-file", function() switched = false end)
mp.observe_property("hwdec-current", "string", function(_, v)
    if chosen ~= "" or switched or v ~= "no" or mp.get_property("current-vo", "") ~= direct then return end
    switched = true
    set_by_us = false
    mp.set_property("vo", "")
    mp.commandv("seek", "0", "relative+exact")
end)
