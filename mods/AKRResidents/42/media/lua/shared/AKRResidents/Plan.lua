-- Durable logical goals. Engine routes, native references and wall-clock deadlines never persist here.
local P = require("AKRPopulation/Population")
local G = {}
function G.ensure(r)
    if not r.goalPlan then
        r.goalPlan = {
            goal = "civilian_routine",
            revision = 0,
            facts = 1,
            phase = 0,
            cursor = 1,
            actions = {},
            status = "needs_plan",
            home = P.copy(r.position),
            activity = P.copy(r.anchors[1]),
            waitRemaining = 2,
            source = "none",
        }
    end
    return r.goalPlan
end
-- Travel is a committed one-milestone goal, not a shortened house routine.
function G.finished(r)
    local g = G.ensure(r)
    return g.phase
        >= (g.goal == "civilian_outing" and #g.steps or g.goal == "civilian_travel" and 1 or 3)
end
function G.assignTravel(r, target, gait)
    local g = G.ensure(r)
    assert(r.life ~= "DEAD" and r.state ~= "TERMINAL", "terminal_resident")
    assert(not G.current(r) and g.phase == 0 and g.revision == 0, "goal_already_started")
    assert(gait == "WALK" or gait == "RUN", "invalid_travel_gait")
    for _, key in ipairs({ "x", "y", "z" }) do
        local value = target and target[key]
        assert(
            type(value) == "number" and value == value and math.abs(value) < 1000000,
            "invalid_travel_target"
        )
    end
    assert(
        target.x >= 0
            and target.x <= 100000
            and target.y >= 0
            and target.y <= 100000
            and target.z >= -32
            and target.z <= 32
            and target.z == math.floor(target.z),
        "invalid_travel_target"
    )
    g.goal = "civilian_travel"
    g.activity = P.copy(target)
    g.locomotion = gait
    r.planEnabled = true
end
-- Rearm only a completed outing (or an unstarted initial goal), retaining monotonic facts/revisions.
function G.assignOuting(r, steps)
    local g = G.ensure(r)
    assert(r.life ~= "DEAD" and r.state ~= "TERMINAL", "terminal_resident")
    assert(not G.current(r) and (G.finished(r) or g.revision == 0), "goal_already_started")
    assert(type(steps) == "table" and #steps >= 1 and #steps <= 6, "outing_steps")
    for _, step in ipairs(steps) do
        assert(step.kind == "WALK" or step.kind == "WAIT" or step.kind == "REST", "outing_kind")
        assert(
            step.kind ~= "WALK" or step.locomotion == "WALK" or step.locomotion == "RUN",
            "outing_gait"
        )
        if step.kind == "REST" then
            local targetId = step.targetId or step.target_id
            local seconds = step.durationSeconds or step.duration_seconds
            assert(type(targetId) == "string" and #targetId > 0 and #targetId <= 160, "rest_target")
            assert(
                type(seconds) == "number"
                    and seconds == seconds
                    and seconds == math.floor(seconds)
                    and seconds >= 1
                    and seconds <= 180,
                "rest_duration"
            )
            step.targetId, step.durationSeconds = targetId, seconds
        end
        for _, key in ipairs({ "x", "y", "z" }) do
            local v = step.target and step.target[key]
            assert(type(v) == "number" and v == v and math.abs(v) < 1000000, "outing_target")
        end
        assert(
            step.target.x >= 0
                and step.target.x <= 100000
                and step.target.y >= 0
                and step.target.y <= 100000
                and step.target.z >= -32
                and step.target.z <= 32
                and step.target.z == math.floor(step.target.z),
            "outing_target"
        )
        local seconds = step.waitSeconds or 0
        assert(
            type(seconds) == "number" and seconds == seconds and seconds >= 0 and seconds <= 90,
            "outing_wait"
        )
    end
    g.steps = P.copy(steps)
    g.goal, g.phase, g.cursor, g.actions, g.status = "civilian_outing", 0, 1, {}, "needs_plan"
    g.facts = g.facts + 1
    g.activity = P.copy(steps[1].target)
    r.planEnabled, r.planWaitAt, r.planWaitAction, r.planRequestedAt = true, nil, nil, nil
end
local function gait(a)
    if type(a.locomotion) == "number" then
        return ({ [1] = "IDLE", [2] = "WALK", [3] = "RUN" })[a.locomotion]
    end
    return a.locomotion
end
local function actionKind(a)
    return type(a.kind) == "number"
            and ({ [1] = "WAIT", [2] = "WALK", [3] = "EAT", [4] = "REST", [19] = "COLLECT" })[a.kind]
        or a.kind
end
local function targetId(a)
    return a.targetId or a.target_id
end
local function restSeconds(a)
    local seconds = a.durationSeconds or a.duration_seconds
    if seconds ~= nil then
        return seconds
    end
    local hours = a.durationHours or a.duration_hours
    if type(hours) ~= "number" then
        return nil
    end
    local converted = hours * 3600
    if converted == converted and math.abs(converted) < math.huge then
        local nearest = math.floor(converted + 0.5)
        if math.abs(converted - nearest) <= 0.000001 then
            return nearest
        end
    end
    return converted
end
function G.current(r)
    local g = G.ensure(r)
    return g.actions[g.cursor]
end
function G.accept(r, p)
    if r.life == "DEAD" or r.state == "TERMINAL" then
        return false, "terminal_resident"
    end
    local g = G.ensure(r)
    if
        p.resident_id ~= r.id
        or p.generation ~= r.generation
        or p.based_on_revision ~= g.facts
        or p.plan_revision <= g.revision
    then
        return false, "stale_plan"
    end
    if G.current(r) or G.finished(r) then
        return false, "committed_action"
    end
    if p.goal ~= g.goal or type(p.actions) ~= "table" or #p.actions < 1 or #p.actions > 6 then
        return false, "unsupported_plan"
    end
    local activityKind = g.collectItem and "COLLECT" or "WAIT"
    local expected = g.goal == "civilian_travel" and { "WALK" }
        or ({
            [0] = { "WALK", activityKind, "WALK" },
            [1] = { activityKind, "WALK" },
            [2] = { "WALK" },
        })[g.phase]
    if g.goal == "civilian_outing" then
        expected = {}
        for i = g.phase + 1, #g.steps do
            expected[#expected + 1] = g.steps[i].kind
        end
    end
    if not expected or #p.actions ~= #expected then
        return false, "routine_shape"
    end
    if g.goal ~= "civilian_outing" then
        for _, action in ipairs(p.actions) do
            if action.kind == "REST" or action.kind == 4 then
                return false, "rest_target_not_committed"
            end
        end
    end
    for i, a in ipairs(p.actions) do
        local kind = actionKind(a)
        local target = g.goal == "civilian_travel" and g.activity
            or (expected[i] == "WAIT" or expected[i] == "COLLECT") and g.activity
            or (i == #expected and g.home or g.activity)
        local milestone = (g.goal == "civilian_outing" and g.steps[g.phase + i]) or nil
        if milestone then
            target = milestone.target
        end
        local kindMatches = kind == expected[i]
        local expectedTargetId = milestone and (milestone.targetId or milestone.target_id)
        local expectedDuration = milestone
            and (milestone.durationSeconds or milestone.duration_seconds)
        local actualTargetId = targetId(a)
        local actualDuration = kind == "REST" and restSeconds(a) or nil
        if
            not kindMatches
            or type(a.id) ~= "string"
            or #a.id > 160
            or (g.goal == "civilian_travel" and gait(a) ~= g.locomotion)
            or (milestone and kind == "WALK" and gait(a) ~= milestone.locomotion)
            or (kind == "REST" and (type(actualTargetId) ~= "string" or #actualTargetId == 0 or #actualTargetId > 160))
            or (kind == "REST" and (type(actualDuration) ~= "number" or actualDuration ~= actualDuration or actualDuration < 1 or actualDuration > 180 or actualDuration ~= math.floor(
                actualDuration
            )))
            or (expectedTargetId ~= nil and actualTargetId ~= expectedTargetId)
            or (expectedDuration ~= nil and actualDuration ~= expectedDuration)
            or not a.target
            or a.target.x ~= target.x
            or a.target.y ~= target.y
            or a.target.z ~= target.z
        then
            return false, "routine_action"
        end
    end
    g.actions = P.copy(p.actions)
    for i, a in ipairs(g.actions) do
        if g.goal == "civilian_outing" then
            local step = g.steps[g.phase + i]
            a.waitSeconds = step.waitSeconds or 0
            if step.kind == "REST" then
                a.targetId = step.targetId or step.target_id
                a.durationSeconds = step.durationSeconds or step.duration_seconds
            end
        end
        a.locomotion = gait(a) or ((a.kind == 2 or a.kind == "WALK") and "WALK" or "IDLE")
        if type(a.kind) == "number" then
            a.kind = actionKind(a)
        end
        if a.kind == "REST" then
            a.targetId = targetId(a)
            a.durationSeconds = restSeconds(a)
        end
    end
    g.cursor = 1
    g.revision = p.plan_revision
    g.source = "worker"
    g.status = "active"
    return true
end
function G.fallback(r)
    if r.life == "DEAD" or r.state == "TERMINAL" then
        return
    end
    local g = G.ensure(r)
    if G.current(r) or G.finished(r) then
        return
    end
    g.revision = g.revision + 1
    g.actions = {}
    g.cursor = 1
    local function add(kind, target)
        g.actions[#g.actions + 1] = {
            id = r.id .. ":local:" .. g.revision .. ":" .. #g.actions,
            kind = kind,
            target = P.copy(target),
            locomotion = kind == "WALK" and (g.locomotion or "WALK") or "IDLE",
        }
    end
    if g.goal == "civilian_outing" then
        for i = g.phase + 1, #g.steps do
            local step = g.steps[i]
            add(step.kind, step.target)
            local a = g.actions[#g.actions]
            a.locomotion, a.waitSeconds = step.locomotion or "IDLE", step.waitSeconds or 0
            if step.kind == "REST" then
                a.targetId = step.targetId or step.target_id
                a.durationSeconds = step.durationSeconds or step.duration_seconds
            end
        end
    elseif g.goal == "civilian_travel" then
        add("WALK", g.activity)
    else
        if g.phase == 0 then
            add("WALK", g.activity)
        end
        if g.phase <= 1 then
            add(g.collectItem and "COLLECT" or "WAIT", g.activity)
        end
        add("WALK", g.home)
    end
    g.status = "active"
    g.source = "fallback"
end
function G.complete(r, id)
    if r.life == "DEAD" or r.state == "TERMINAL" then
        return false
    end
    local g = G.ensure(r)
    local a = G.current(r)
    if not a or a.id ~= id then
        return false
    end
    G.outcome(
        r,
        a,
        "completed",
        a.kind == "COLLECT" and "interaction_complete" or "destination_or_wait_complete"
    )
    g.phase = g.phase + 1
    g.cursor = g.cursor + 1
    g.facts = g.facts + 1
    g.status = G.finished(r) and "complete" or "active"
    return true
end
function G.outcome(r, a, state, reason)
    local g = G.ensure(r)
    g.outcomes = g.outcomes or {}
    assert(#g.outcomes < 6, "outcome_delivery_required")
    g.outcomes[#g.outcomes + 1] = {
        action = a.id,
        generation = r.generation,
        planRevision = g.revision,
        state = state,
        reason = reason,
    }
end
function G.cancelCurrent(r, state, reason)
    local g = G.ensure(r)
    local a = G.current(r)
    if a then
        G.outcome(r, a, state or "cancelled", reason or "execution_disposed")
    end
    g.actions = {}
    g.cursor = 1
    g.facts = g.facts + 1
    if not G.finished(r) then
        g.status = "needs_plan"
    end
    return r
end
function G.suspend(r, reason)
    local g = G.ensure(r)
    if g.status ~= "complete" then
        g.status = "suspended"
        g.reason = reason
    end
end
function G.resume(r)
    local g = G.ensure(r)
    if g.status == "suspended" then
        g.status = "active"
        g.reason = nil
    end
end
function G.detach(r)
    G.suspend(r, "dematerialized")
    r.moving = false
    r.requestPending = false
    r.plannedThreats = nil
    r.threats = nil
    r.nextDecision = 0
    r.nextRepath = 0
    r.lastNow = nil
    r.lastKnown = nil
    r.nextDefense = 0
    r.combatDeadline = 0
    r.pausedAt = nil
    r.requestAt = nil
    r.state = (r.life == "DEAD" or r.state == "TERMINAL") and "TERMINAL" or "IDLE"
    r.revision = r.revision + 1
    r.lastThreat = -1000000
    r.planWaitAt = nil
    r.planRequestedAt = nil
    r.deadline = 0
end
return G
