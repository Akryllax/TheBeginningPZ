-- Read-only, targeted diagnostics. No subscriptions means no native snapshot work.
local K = require("AKRCore/Core")
local subscribers, sequence = {}, 0
local function allowed(p)
    if
        not p
        or p:getAccessLevel() ~= "admin"
        or not AKRRuntime
        or not getServerName():match("^AKR_DayOne_Test_")
    then
        return false
    end
    local c = AKREncounterWatch
    return not c or not c.viewers or c.viewers[p:getUsername()] ~= nil
end
K.Dispatch.on(
    K.instance().dispatch,
    "OnClientCommand",
    "AKRDevTools.npcDebugSubscribe",
    function(module, command, p, args)
        if
            module ~= "AKRDevTools"
            or command ~= "npcDebugSubscribe"
            or not allowed(p)
            or type(args) ~= "table"
            or type(args.enabled) ~= "boolean"
        then
            return
        end
        local name = p:getUsername()
        if not args.enabled then
            subscribers[name] = nil
            return
        end
        local selected = args.selected
        if
            type(selected) ~= "number"
            or selected ~= math.floor(selected)
            or (selected ~= -2 and selected < 4096)
            or selected > 4127
        then
            selected = 4096
        end
        local count = 0
        for _ in pairs(subscribers) do
            count = count + 1
        end
        if not subscribers[name] and count >= 4 then
            return
        end
        local sub = subscribers[name] or { last = 0, detail = 0 }
        if sub.selected ~= selected then
            sub.detail = 0
        end
        sub.player = p
        sub.selected = selected
        sub.expires = getTimestampMs() + 2500
        subscribers[name] = sub
    end
)
K.Dispatch.on(K.instance().dispatch, "OnTick", "AKRDevTools.npcDebugSnapshot", function()
    local now = getTimestampMs()
    for name, sub in pairs(subscribers) do
        if now > sub.expires or not allowed(sub.player) then
            subscribers[name] = nil
        elseif now - sub.last >= 250 and AKRRuntime.npcDebug then
            sub.last = now
            local detail = now - sub.detail >= 500
            if detail then
                sub.detail = now
            end
            local ok, rows = pcall(AKRRuntime.npcDebug, detail and sub.selected or -1)
            if ok and type(rows) == "table" and #rows <= 32 then
                sequence = sequence + 1
                sendServerCommand(sub.player, "AKRDevTools", "npcDebugSnapshot", {
                    version = 1,
                    epoch = AKRRuntime.epoch,
                    sequence = sequence,
                    selected = sub.selected,
                    detail = detail,
                    rows = rows,
                })
            end
        end
    end
end)
