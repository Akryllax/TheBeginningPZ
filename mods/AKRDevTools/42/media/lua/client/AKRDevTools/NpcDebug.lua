-- Client presentation only. Use engine queued drawing, never raw OpenGL or transform writes.
local K = require("AKRCore/Core")
require("ISUI/ISPanel")
require("ISUI/ISCollapsableWindow")
require("ISUI/ISButton")
local D = AKRNpcDebug
    or {
        enabled = false,
        selected = 4096,
        rows = {},
        colors = {},
        received = 0,
        last = 0,
        paths = true,
        labels = true,
        rejected = true,
    }
AKRNpcDebug = D
local palette = { { 0.15, 0.9, 1 }, { 1, 0.82, 0.2 }, { 0.78, 0.55, 1 }, { 0.35, 1, 0.45 } }
local Overlay = ISPanel:derive("AKRNpcDebugOverlay")
local Panel = ISCollapsableWindow:derive("AKRNpcDebugPanel")
local function player()
    return getSpecificPlayer(0)
end
local function admin()
    local p = player()
    return p and p:getAccessLevel() == "admin"
end
local function subscribe()
    local p = player()
    if p and admin() then
        sendClientCommand(
            p,
            "AKRDevTools",
            "npcDebugSubscribe",
            { enabled = D.enabled, selected = D.selected }
        )
    end
end
local function finite(n)
    return type(n) == "number" and n == n and math.abs(n) < 100000
end
local function routeOK(route, maximum)
    if type(route) ~= "table" or #route > maximum then
        return false
    end
    for _, p in ipairs(route) do
        if type(p) ~= "table" or not finite(p.x) or not finite(p.y) or not finite(p.z) then
            return false
        end
    end
    return true
end
local function line(ui, x1, y1, x2, y2, c, alpha)
    if D.drawn >= 512 then
        return
    end
    D.drawn = D.drawn + 1
    ui:drawLine(nil, x1, y1, x2, y2, 2, alpha, c[1], c[2], c[3])
end
local function project(p)
    local n = player():getPlayerNum()
    return isoToScreenX(n, p.x, p.y, p.z), isoToScreenY(n, p.x, p.y, p.z)
end
local function path(ui, route, first, color, alpha, dashed)
    if not route then
        return
    end
    local z = math.floor(player():getZ())
    for i = math.max(2, first or 2), #route do
        local a, b = route[i - 1], route[i]
        if math.floor(a.z) == z and math.floor(b.z) == z then
            local x1, y1 = project(a)
            local x2, y2 = project(b)
            local visible = math.max(x1, x2) >= 0
                and math.min(x1, x2) <= ui.width
                and math.max(y1, y2) >= 0
                and math.min(y1, y2) <= ui.height
            if visible then
                if dashed then
                    local distance = math.sqrt((x2 - x1) ^ 2 + (y2 - y1) ^ 2)
                    local count = math.min(16, math.max(1, math.ceil(distance / 12)))
                    for j = 0, count - 1 do
                        local t, u = j / count, math.min(1, (j + 0.55) / count)
                        line(
                            ui,
                            x1 + (x2 - x1) * t,
                            y1 + (y2 - y1) * t,
                            x1 + (x2 - x1) * u,
                            y1 + (y2 - y1) * u,
                            color,
                            alpha
                        )
                    end
                else
                    line(ui, x1, y1, x2, y2, color, alpha)
                end
                if i % 4 == 0 then
                    local angle = math.atan2(y2 - y1, x2 - x1)
                    for _, side in ipairs({ -0.5, 0.5 }) do
                        line(
                            ui,
                            x2,
                            y2,
                            x2 - 7 * math.cos(angle + side),
                            y2 - 7 * math.sin(angle + side),
                            color,
                            alpha
                        )
                    end
                end
            end
        end
    end
end
function Overlay:prerender() end -- No fullscreen panel background.
function Overlay:render()
    if not D.enabled or not player() or getTimestampMs() - D.received > 2500 then
        return
    end
    D.drawn = 0
    self:setWidth(getCore():getScreenWidth())
    self:setHeight(getCore():getScreenHeight())
    for _, r in ipairs(D.rows) do
        local actor = getPlayerByOnlineID(r.actor)
        local c = palette[D.colors[r.id] or 1]
        if actor and math.floor(actor:getZ()) == math.floor(player():getZ()) then
            if D.paths and r.actor == D.selected then
                local detail = D.details
                if
                    detail
                    and detail.id == r.id
                    and detail.generation == r.generation
                    and detail.action == r.action
                then
                    path(self, detail.route, detail.edge and detail.edge + 1, c, 0.5, false)
                    local active = {}
                    for i = math.max(1, detail.edge or 1), math.min(#(detail.route or {}), (detail.edge or 1) + 8) do
                        active[#active + 1] = detail.route[i]
                    end
                    path(self, active, 2, c, 1, false)
                    for _, f in ipairs(detail.future or {}) do
                        path(
                            self,
                            f.route,
                            2,
                            f.status == "rejected" and { 1, 0.2, 0.2 } or c,
                            0.65 / (1 + 0.2 * f.index),
                            true
                        )
                    end
                    if D.rejected then
                        for _, rejected in ipairs(detail.rejections or {}) do
                            path(self, rejected.route, 2, { 1, 0.15, 0.15 }, 1, true)
                        end
                    end
                end
            end
            if D.labels then
                local x, y = project({ x = actor:getX(), y = actor:getY(), z = actor:getZ() })
                if x >= 0 and x <= self.width and y >= 0 and y <= self.height then
                    local label = string.format(
                        "%s | %s | next %s",
                        r.id,
                        r.state,
                        (r.future[1] and r.future[1].status) or "none"
                    )
                    self:drawText(label, x - 70, y - 90, c[1], c[2], c[3], 1, UIFont.Small)
                end
            end
        end
    end
end
function Panel:createChildren()
    ISCollapsableWindow.createChildren(self)
    local labels = { { "Paths", "paths" }, { "Labels", "labels" }, { "Rejected", "rejected" } }
    for i, item in ipairs(labels) do
        local key = item[2]
        local button = ISButton:new(8 + (i - 1) * 100, 28, 96, 22, item[1], self, function()
            D[key] = not D[key]
        end)
        button:initialise()
        self:addChild(button)
    end
    self.actorButtons = {}
    for i = 1, 4 do
        local index = i
        local button = ISButton:new(8, 55 + (i - 1) * 24, 320, 22, "—", self, function()
            if D.rows[index] then
                D.selected = D.rows[index].actor
                D.details = nil
                subscribe()
            end
        end)
        button:initialise()
        self:addChild(button)
        self.actorButtons[i] = button
    end
end
function Panel:prerender()
    ISCollapsableWindow.prerender(self)
    for i, b in ipairs(self.actorButtons) do
        local r = D.rows[i]
        b:setTitle(
            r and (r.id .. " | " .. r.state .. (r.actor == D.selected and " *" or "")) or "—"
        )
        b:setEnable(r ~= nil)
    end
    local y = 155
    local function text(s)
        self:drawText(tostring(s), 10, y, 0.9, 0.9, 0.9, 1, UIFont.Small)
        y = y + 17
    end
    text("Bright=current; dim=tail; dashed=prepared; red=rejected")
    if getTimestampMs() - D.received > 2500 then
        text("STALE: waiting for server diagnostics")
        return
    end
    local r = D.details
    if not r then
        text("Select an NPC for details")
        return
    end
    text("Goal: " .. tostring(r.goal) .. " | source: " .. tostring(r.source))
    text(
        "Action: "
            .. tostring(r.action)
            .. " | edge "
            .. tostring(r.edge)
            .. " | buffered "
            .. tostring(r.buffered)
    )
    text(
        "Prefetch depth "
            .. tostring(r.depth)
            .. " | hits "
            .. tostring(r.hits)
            .. " | discarded "
            .. tostring(r.discards)
    )
    text("Reason: " .. tostring(r.reason))
    for i, a in ipairs(r.actions or {}) do
        text((i == (r.cursor or 0) and "> " or "  ") .. i .. ". " .. a.kind .. " " .. a.id)
    end
    for _, f in ipairs(r.future or {}) do
        text(
            "n+"
                .. f.index
                .. ": "
                .. f.status
                .. " "
                .. f.action
                .. (f.truncated and " [geometry omitted]" or "")
        )
    end
    for _, rejection in ipairs(r.rejections or {}) do
        text("REJECTED: " .. rejection.reason)
    end
end
function Panel:close()
    D.setEnabled(false)
end
function D.setEnabled(enabled)
    if enabled == D.enabled then
        return
    end
    if enabled and not admin() then
        return
    end
    if enabled and not D.overlay then
        D.overlay = Overlay:new(0, 0, getCore():getScreenWidth(), getCore():getScreenHeight())
        D.overlay:initialise()
        D.overlay:setWantMouseEvents(false)
        D.overlay:setWantKeyEvents(false)
        D.overlay:addToUIManager()
        D.overlay:backMost()
        D.panel = Panel:new(math.max(10, getCore():getScreenWidth() - 365), 60, 350, 480)
        D.panel.title = "NPC navigation debug"
        D.panel:initialise()
        D.panel:addToUIManager()
    end
    D.enabled = enabled
    if D.overlay then
        D.overlay:setVisible(enabled)
        D.panel:setVisible(enabled)
    end
    if not enabled then
        D.rows = {}
        D.details = nil
    end
    subscribe()
end
K.Dispatch.on(
    K.instance().dispatch,
    "OnServerCommand",
    "AKRDevTools.npcDebug",
    function(module, command, args)
        if module ~= "AKRDevTools" or type(args) ~= "table" then
            return
        end
        if
            command == "encounterConfig"
            and args.viewers
            and player()
            and args.viewers[player():getUsername()]
        then
            if D.autoEvent ~= args.event or D.autoEpoch ~= args.epoch then
                D.autoEvent = args.event
                D.autoEpoch = args.epoch
                D.setEnabled(true)
            end
            return
        end
        if
            command ~= "npcDebugSnapshot"
            or not D.enabled
            or args.version ~= 1
            or type(args.epoch) ~= "string"
            or #args.epoch > 128
            or type(args.sequence) ~= "number"
            or args.sequence ~= args.sequence
            or args.sequence == math.huge
            or args.sequence < 1
            or args.sequence ~= math.floor(args.sequence)
            or type(args.rows) ~= "table"
            or #args.rows > 4
        then
            return
        end
        if D.epoch == args.epoch and D.sequence and args.sequence <= D.sequence then
            return
        end
        for _, r in ipairs(args.rows) do
            if
                type(r) ~= "table"
                or type(r.id) ~= "string"
                or #r.id > 160
                or type(r.actor) ~= "number"
                or r.actor < 4096
                or r.actor > 4099
                or r.actor ~= math.floor(r.actor)
                or type(r.generation) ~= "number"
                or r.generation < 1
                or r.generation ~= math.floor(r.generation)
                or r.generation == math.huge
                or type(r.state) ~= "string"
                or #r.state > 32
                or type(r.action) ~= "string"
                or #r.action > 160
                or type(r.reason) ~= "string"
                or #r.reason > 1000
                or (r.rejections and (type(r.rejections) ~= "table" or #r.rejections > 2))
                or (r.actions and (type(r.actions) ~= "table" or #r.actions > 6))
                or type(r.future) ~= "table"
                or #r.future > 6
            then
                return
            end
            if r.route and not routeOK(r.route, 128) then
                return
            end
            for _, f in ipairs(r.future) do
                if
                    type(f) ~= "table"
                    or type(f.status) ~= "string"
                    or #f.status > 32
                    or type(f.action) ~= "string"
                    or #f.action > 160
                    or type(f.index) ~= "number"
                    or f.index < 1
                    or f.index > 6
                    or (f.route and not routeOK(f.route, 64))
                then
                    return
                end
            end
            for _, a in ipairs(r.actions or {}) do
                if
                    type(a) ~= "table"
                    or type(a.kind) ~= "string"
                    or type(a.id) ~= "string"
                    or #a.id > 160
                then
                    return
                end
            end
            for _, j in ipairs(r.rejections or {}) do
                if
                    type(j) ~= "table"
                    or type(j.reason) ~= "string"
                    or #j.reason > 320
                    or not routeOK(j.route, 32)
                then
                    return
                end
            end
        end
        if D.epoch ~= args.epoch then
            D.details = nil
            D.colors = {}
        end
        D.epoch = args.epoch
        D.sequence = args.sequence
        D.received = getTimestampMs()
        D.rows = args.rows
        local selectedPresent = false
        local activeIds = {}
        local used = {}
        for _, r in ipairs(D.rows) do
            activeIds[r.id] = true
            if r.actor == D.selected then
                selectedPresent = true
            end
            local color = D.colors[r.id]
            if not color or used[color] then
                for i = 1, 4 do
                    if not used[i] then
                        color = i
                        break
                    end
                end
            end
            D.colors[r.id] = color
            used[color] = true
            if args.detail and r.actor == D.selected then
                D.details = r
            end
            if
                D.details
                and r.actor == D.selected
                and (
                    D.details.id ~= r.id
                    or D.details.generation ~= r.generation
                    or D.details.action ~= r.action
                    or D.details.revision ~= r.revision
                    or D.details.geometry ~= r.geometry
                    or D.details.planRevision ~= r.planRevision
                )
            then
                D.details = nil
            end
        end
        if not selectedPresent then
            D.details = nil
        end
        local count = 0
        for _ in pairs(D.colors) do
            count = count + 1
        end
        if count > 64 then
            for id in pairs(D.colors) do
                if not activeIds[id] then
                    D.colors[id] = nil
                end
            end
        end
    end
)
K.Dispatch.on(K.instance().dispatch, "OnTick", "AKRDevTools.npcDebugHeartbeat", function()
    if not D.enabled then
        return
    end
    if not admin() then
        D.setEnabled(false)
        return
    end
    local now = getTimestampMs()
    if now - D.last >= 1000 then
        D.last = now
        subscribe()
    end
    if now - D.received > 2500 then
        D.rows = {}
        D.details = nil
    end
end)
K.Dispatch.on(
    K.instance().dispatch,
    "OnFillWorldObjectContextMenu",
    "AKRDevTools.npcDebugMenu",
    function(index, context, objects, test)
        if not test and admin() then
            context:addOption(
                D.enabled and "Hide NPC debug overlay" or "NPC debug overlay",
                nil,
                function()
                    D.setEnabled(not D.enabled)
                end
            )
        end
    end
)
