-- Client presentation only. Use engine queued drawing, never raw OpenGL or transform writes.
local K = require("AKRCore/Core")
require("ISUI/ISPanel")
require("ISUI/ISCollapsableWindow")
require("ISUI/ISButton")
require("ISUI/ISComboBox")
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
D.detailRows = D.detailRows or {}
local ALL = -2
local function shortName(id)
    return tostring(id or ""):gsub(
        "^%x%x%x%x%x%x%x%x%-%x%x%x%x%-%x%x%x%x%-%x%x%x%x%-%x%x%x%x%x%x%x%x%x%x%x%x%.",
        ""
    )
end
D.shortName = shortName
local function shown(actor)
    return D.selected == ALL or D.selected == actor
end
local function trim(value, maximum)
    local text = shortName(value)
    return #text > maximum and text:sub(1, maximum - 3) .. "..." or text
end
local palette = { { 0.15, 0.9, 1 }, { 1, 0.82, 0.2 }, { 0.78, 0.55, 1 }, { 0.35, 1, 0.45 } }
for i = 5, 32 do
    local angle = i * 2.3999632297
    palette[i] = {
        0.55 + 0.35 * math.cos(angle),
        0.55 + 0.35 * math.cos(angle + 2.094),
        0.55 + 0.35 * math.cos(angle + 4.189),
    }
end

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
function D.select(actor)
    D.selected = actor
    D.details = nil
    D.detailRows = {}
    subscribe()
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
local function pointOK(point)
    return type(point) == "table" and finite(point.x) and finite(point.y) and finite(point.z)
end
local function blockedText(detail)
    if type(detail) ~= "table" then
        return nil
    end
    return "BLOCKED | stage "
        .. tostring(detail.stage or "unknown")
        .. " | edge "
        .. tostring(detail.edgeText or "none")
        .. " | obstacle "
        .. tostring(detail.obstacle or "unknown")
        .. " | wait "
        .. tostring(detail.wait or "unknown")
        .. " | recovery "
        .. tostring(detail.recovery or "unknown")
end
local function line(ui, x1, y1, x2, y2, c, alpha)
    if D.drawn >= math.min(512, D.actorLimit or 512) then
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
local function legNumber(detail, action, fallback)
    local n = 0
    for _, a in ipairs(detail.actions or {}) do
        if a.kind == "WALK" then
            n = n + 1
        end
        if a.id == action then
            return math.max(1, n)
        end
    end
    return fallback
end
local function legLabel(ui, route, label, color, offset)
    if not route or #route == 0 then
        return
    end
    local point = route[#route]
    if math.floor(point.z) ~= math.floor(player():getZ()) then
        return
    end
    local x, y = project(point)
    y = y - 18 - (offset or 0)
    if x < 0 or x > ui.width or y < 0 or y > ui.height then
        return
    end
    ui:drawText(label, x + 5, y + 1, 0, 0, 0, 1, UIFont.Small)
    ui:drawText(label, x + 4, y, color[1], color[2], color[3], 1, UIFont.Small)
end
local function failedGoalLabel(ui, failure)
    local point = failure.goal
    if not pointOK(point) and type(failure.route) == "table" then
        point = failure.route[#failure.route]
    end
    if not pointOK(point) or math.floor(point.z) ~= math.floor(player():getZ()) then
        return
    end
    local x, y = project(point)
    if x < 0 or x > ui.width or y < 0 or y > ui.height then
        return
    end
    local label = "FAILED " .. tostring(failure.stage or "path") .. ": " .. tostring(failure.reason)
    ui:drawRect(x - 3, y - 3, 6, 6, 1, 1, 0.15, 0.15)
    ui:drawText(label, x + 5, y + 1, 0, 0, 0, 1, UIFont.Small)
    ui:drawText(label, x + 4, y, 1, 0.2, 0.2, 1, UIFont.Small)
end
function Overlay:prerender() end -- No fullscreen panel background.
function Overlay:render()
    if not D.enabled or not player() or getTimestampMs() - D.received > 2500 then
        return
    end
    D.drawn = 0
    self:setWidth(getCore():getScreenWidth())
    self:setHeight(getCore():getScreenHeight())
    local visibleCount = 0
    for _, r in ipairs(D.rows) do
        if shown(r.actor) then
            visibleCount = visibleCount + 1
        end
    end
    for _, r in ipairs(D.rows) do
        D.actorLimit = D.drawn + math.floor(512 / math.max(1, visibleCount))
        local actor = getPlayerByOnlineID(r.actor)
        local c = palette[D.colors[r.id] or 1]
        if actor and math.floor(actor:getZ()) == math.floor(player():getZ()) then
            if D.paths and shown(r.actor) then
                local detail = D.detailRows[r.actor]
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
                    local currentLeg = legNumber(detail, detail.action, 1)
                    local prefix = D.selected == ALL and (shortName(r.id) .. " | ") or ""
                    legLabel(self, detail.route, prefix .. "Leg " .. currentLeg .. " - current", c)
                    for _, f in ipairs(detail.future or {}) do
                        path(
                            self,
                            f.route,
                            2,
                            f.status == "rejected" and { 1, 0.2, 0.2 } or c,
                            0.65 / (1 + 0.2 * f.index),
                            true
                        )
                        legLabel(
                            self,
                            f.route,
                            prefix
                                .. "Leg "
                                .. legNumber(detail, f.action, currentLeg + f.index)
                                .. " - "
                                .. f.status,
                            c,
                            f.index * 14
                        )
                    end
                    if D.rejected then
                        for _, rejected in ipairs(detail.rejections or {}) do
                            if #(rejected.route or {}) >= 2 then
                                path(self, rejected.route, 2, { 1, 0.15, 0.15 }, 1, true)
                            end
                            failedGoalLabel(self, rejected)
                        end
                    end
                end
            end
            if D.labels then
                local x, y = project({ x = actor:getX(), y = actor:getY(), z = actor:getZ() })
                if x >= 0 and x <= self.width and y >= 0 and y <= self.height then
                    local label = string.format(
                        "%s | %s | next %s",
                        shortName(r.id),
                        r.state,
                        (r.future[1] and r.future[1].status) or "none"
                    )
                    self:drawText(label, x - 70, y - 90, c[1], c[2], c[3], 1, UIFont.Small)
                end
            end
        end
    end
end
local function buttonState(button, title, enabled)
    button:setTitle(title .. (enabled and " [ON]" or " [OFF]"))
    button.backgroundColor = enabled and { r = 0.12, g = 0.38, b = 0.32, a = 1 }
        or { r = 0.16, g = 0.16, b = 0.16, a = 1 }
    button.borderColor = enabled and { r = 0.25, g = 0.85, b = 0.65, a = 1 }
        or { r = 0.4, g = 0.4, b = 0.4, a = 1 }
end
function Panel:createChildren()
    ISCollapsableWindow.createChildren(self)
    self.toggles = {}
    local labels = { { "Paths", "paths" }, { "Labels", "labels" }, { "Rejected", "rejected" } }
    for i, item in ipairs(labels) do
        local key, title = item[2], item[1]
        local button = ISButton:new(8 + (i - 1) * 130, 28, 126, 22, title, self, function()
            D[key] = not D[key]
        end)
        button:initialise()
        self:addChild(button)
        self.toggles[#self.toggles + 1] = { button = button, key = key, title = title }
    end
    self.actorSelect = ISComboBox:new(8, 57, 270, 24, self, function(panel, combo)
        local actor = combo:getOptionData(combo.selected)
        if actor then
            D.select(actor)
        end
    end)
    self.actorSelect:initialise()
    self:addChild(self.actorSelect)
    self.allButton = ISButton:new(284, 57, 110, 24, "All NPCs", self, function()
        D.select(ALL)
    end)
    self.allButton:initialise()
    self:addChild(self.allButton)
end
function Panel:prerender()
    ISCollapsableWindow.prerender(self)
    for _, toggle in ipairs(self.toggles) do
        buttonState(toggle.button, toggle.title, D[toggle.key])
    end
    local signature = ""
    for _, r in ipairs(D.rows) do
        signature = signature .. r.actor .. ":" .. r.id .. ";"
    end
    if signature ~= self.actorSignature then
        self.actorSignature = signature
        self.actorSelect:clear()
        -- In All mode the placeholder makes choosing the previously selected NPC a real change.
        self.actorSelect:addOptionWithData("Select one NPC...", nil)
        for _, r in ipairs(D.rows) do
            self.actorSelect:addOptionWithData(shortName(r.id), r.actor)
        end
    end
    self.actorSelect:setSelected(1)
    if D.selected ~= ALL then
        self.actorSelect:setSelectedData(D.selected)
    end
    self.allButton:setTitle(D.selected == ALL and "All NPCs [ON]" or "All NPCs")
    self.allButton.backgroundColor = D.selected == ALL and { r = 0.12, g = 0.38, b = 0.32, a = 1 }
        or { r = 0.16, g = 0.16, b = 0.16, a = 1 }
    local y = 90
    local function text(value, color)
        color = color or { 0.9, 0.9, 0.9 }
        self:drawText(trim(value, 62), 12, y, color[1], color[2], color[3], 1, UIFont.Small)
        y = y + 18
    end
    local function card(title, detail, color)
        self:drawRect(8, y, 386, 36, 0.8, 0.09, 0.12, 0.15)
        self:drawRect(8, y, 3, 36, 1, color[1], color[2], color[3])
        text(title, color)
        text(detail)
        y = y + 5
    end
    text("Bright: current | Dim: tail | Dashed: prepared")
    text("Red: rejected | Leg numbers follow WALK actions")
    if getTimestampMs() - D.received > 2500 then
        text("STALE: waiting for server diagnostics", { 1, 0.6, 0.3 })
        return
    end
    local found = false
    for _, summary in ipairs(D.rows) do
        if shown(summary.actor) then
            found = true
            local r = D.detailRows[summary.actor]
            local color = palette[D.colors[summary.id] or 1]
            if not r then
                card(
                    shortName(summary.id) .. " | " .. summary.state,
                    "Waiting for current plan...",
                    color
                )
            elseif D.selected == ALL then
                local current = (r.actions or {})[r.cursor or 0]
                card(
                    shortName(r.id) .. " | " .. r.state,
                    "NOW: "
                        .. (current and current.kind or "idle")
                        .. " | NEXT: "
                        .. ((r.future[1] and r.future[1].status) or "none"),
                    color
                )
                text(
                    r.reason ~= "" and ("  Reason: " .. r.reason)
                        or ("  Goal: " .. tostring(r.goal))
                )
                local blockage = blockedText(r.blockedDetail)
                if blockage then
                    text("  " .. blockage, { 1, 0.35, 0.3 })
                end
                y = y + 5
            else
                card(
                    shortName(r.id) .. " | Goal: " .. tostring(r.goal),
                    "Decision now: "
                        .. r.state
                        .. " | "
                        .. tostring(r.execution or "")
                        .. " | Planner: "
                        .. tostring(r.source),
                    color
                )
                if r.reason ~= "" then
                    text("Reason: " .. r.reason, { 1, 0.7, 0.3 })
                end
                local blockage = blockedText(r.blockedDetail)
                if blockage then
                    text(blockage, { 1, 0.35, 0.3 })
                    text(
                        "  movementFailure "
                            .. tostring(r.blockedDetail.movementFailure or "none")
                            .. " | traversal "
                            .. tostring(r.blockedDetail.traversalReason or "none"),
                        { 1, 0.5, 0.35 }
                    )
                end
                text("Navigation: " .. tostring(r.pathStage or "unknown"))
                if r.activity then
                    text(
                        "Activity: "
                            .. tostring(r.activity.kind)
                            .. " / "
                            .. tostring(r.activity.phase)
                            .. " / "
                            .. tostring(r.activity.state)
                    )
                end
                if r.nextPlan then
                    text("Next plan: " .. tostring(r.nextPlan))
                end
                if r.worker then
                    local workers = r.worker:match("workers=[^ ]+ queued=[^ ]+")
                    local hits = r.worker:match("map_hits=[^ ]+ misses=[^ ]+ loads=[^ ]+")
                    local memory = r.worker:match("cache_bytes=[^ ]+ loading_bytes=[^ ]+")
                    text("Worker (last receipt): " .. (workers or "unavailable"))
                    if hits then
                        text(hits)
                    end
                    if memory then
                        text(memory)
                    end
                end
                text("PLAN  (top to bottom)")
                for i, action in ipairs(r.actions or {}) do
                    local cursor = r.cursor or 0
                    local status = i < cursor and "DONE" or i == cursor and "NOW" or "NEXT"
                    local stateColor = i == cursor and color
                        or i < cursor and { 0.45, 0.5, 0.5 }
                        or { 0.7, 0.75, 0.8 }
                    local preparation = ""
                    for _, f in ipairs(r.future or {}) do
                        if f.action == action.id then
                            preparation = " | " .. f.status
                        end
                    end
                    local title = action.kind == "WALK"
                            and ("Leg " .. legNumber(r, action.id, i) .. ": " .. tostring(
                                action.locomotion or "WALK"
                            ))
                        or action.kind
                    card(
                        status .. "  " .. title .. preparation,
                        i == cursor
                                and ("Executing | edge " .. tostring(r.edge or 0) .. " | buffered " .. tostring(
                                    r.buffered or 0
                                ))
                            or i < cursor and "Completed"
                            or "After preceding action succeeds",
                        stateColor
                    )
                end
                text(
                    "Prefetch: "
                        .. tostring(r.depth)
                        .. " | hits "
                        .. tostring(r.hits)
                        .. " | discarded "
                        .. tostring(r.discards)
                )
                if D.rejected then
                    for _, rejection in ipairs(r.rejections or {}) do
                        local goal = rejection.goal
                        local target = pointOK(goal)
                                and string.format(" goal %.1f,%.1f,%.0f", goal.x, goal.y, goal.z)
                            or ""
                        text(
                            "REJECTED ["
                                .. tostring(rejection.stage or "path")
                                .. "]"
                                .. target
                                .. ": "
                                .. rejection.reason,
                            { 1, 0.3, 0.3 }
                        )
                    end
                end
            end
        end
    end
    if not found then
        text("Waiting for NPCs in this case...")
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
        D.panel = Panel:new(math.max(10, getCore():getScreenWidth() - 415), 60, 405, 590)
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
        D.detailRows = {}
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
            or #args.rows > 32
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
                or r.actor > 4127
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
                or (r.rejections and (type(r.rejections) ~= "table" or #r.rejections > 4))
                or (r.actions and (type(r.actions) ~= "table" or #r.actions > 6))
                or type(r.future) ~= "table"
                or #r.future > 6
            then
                return
            end
            if r.route and not routeOK(r.route, 128) then
                return
            end
            if r.blockedDetail then
                local b = r.blockedDetail
                if
                    type(b) ~= "table"
                    or type(b.stage) ~= "string"
                    or #b.stage > 64
                    or type(b.edgeText) ~= "string"
                    or #b.edgeText > 128
                    or type(b.obstacle) ~= "string"
                    or #b.obstacle > 128
                    or type(b.wait) ~= "string"
                    or #b.wait > 64
                    or type(b.recovery) ~= "string"
                    or #b.recovery > 128
                    or type(b.movementFailure) ~= "string"
                    or #b.movementFailure > 128
                    or type(b.traversalReason) ~= "string"
                    or #b.traversalReason > 128
                    or (b.failedGoal and not pointOK(b.failedGoal))
                    or (
                        b.edge
                        and (
                            type(b.edge) ~= "table"
                            or not pointOK(b.edge.from)
                            or not pointOK(b.edge.to)
                        )
                    )
                then
                    return
                end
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
                    or type(j.stage) ~= "string"
                    or #j.stage > 64
                    or type(j.obstacle) ~= "string"
                    or #j.obstacle > 128
                    or (j.ageMs and (not finite(j.ageMs) or j.ageMs < 0))
                    or not routeOK(j.route, 32)
                    or (j.goal and not pointOK(j.goal))
                    or (
                        j.failedEdge
                        and (
                            type(j.failedEdge) ~= "table"
                            or not pointOK(j.failedEdge.from)
                            or not pointOK(j.failedEdge.to)
                        )
                    )
                then
                    return
                end
            end
        end
        if D.epoch ~= args.epoch then
            D.details = nil
            D.detailRows = {}
            D.colors = {}
        end
        D.epoch = args.epoch
        D.sequence = args.sequence
        D.received = getTimestampMs()
        D.rows = args.rows
        local activeIds = {}
        local used = {}
        for _, r in ipairs(D.rows) do
            activeIds[r.id] = true
            local color = D.colors[r.id]
            if not color or used[color] then
                for i = 1, #palette do
                    if not used[i] then
                        color = i
                        break
                    end
                end
            end
            D.colors[r.id] = color
            used[color] = true
            if args.detail and args.selected == D.selected and shown(r.actor) and r.route then
                r.detailReceived = getTimestampMs()
                D.detailRows[r.actor] = r
            end
            local detail = D.detailRows[r.actor]
            if
                detail
                and (
                    detail.id ~= r.id
                    or detail.generation ~= r.generation
                    or detail.action ~= r.action
                    or detail.revision ~= r.revision
                    or detail.geometry ~= r.geometry
                    or detail.planRevision ~= r.planRevision
                )
            then
                D.detailRows[r.actor] = nil
            end
        end
        for actor, detail in pairs(D.detailRows) do
            if
                not activeIds[detail.id]
                or not shown(actor)
                or getTimestampMs() - (detail.detailReceived or 0) > 2500
            then
                D.detailRows[actor] = nil
            end
        end
        D.details = D.detailRows[D.selected]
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
        D.detailRows = {}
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
