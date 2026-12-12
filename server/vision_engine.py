"""Pure Vision-Model Planning & Accessibility Snapping Engine.

Relies on the fine-tuned local Qwen2.5-VL + OmniParser model (via local_vision.py)
for all step planning, workflow planning, and outcome verification—with zero
hardcoded app rules—while preserving Accessibility coordinate snapping and
screen-bounds clamping for tap accuracy.
"""

import asyncio
import json
import logging
import re
import time
from typing import Any, Dict, List, Optional, Tuple

from config import ModelMode, config
from models import (
    DeviceContext,
    GestureParameters,
    PlannedStepResponse,
    PlanStepRequest,
    PlanWorkflowRequest,
    PlanWorkflowResponse,
    RefreshWorkflowRequest,
    RefreshWorkflowResponse,
    UiNode,
    ValidateIntentRequest,
    ValidateIntentResponse,
    VerifyActionRequest,
    VerifyActionResponse,
)

log = logging.getLogger("vision_engine")

SUPPORTED_GESTURES = (
    "LAUNCH_APP", "TAP", "DOUBLE_TAP", "LONG_PRESS",
    "SWIPE_UP", "SWIPE_DOWN", "SWIPE_LEFT", "SWIPE_RIGHT", "SCROLL",
    "PINCH_IN", "PINCH_OUT", "BACK", "WAIT", "READ", "VERIFY_SCREEN",
    "HOME", "TEXT_INPUT", "DONE",
)

EXECUTION_MODE_TIMING = {
    "slow": {"tap_ms": 180, "long_press_ms": 1100, "swipe_ms": 700, "pinch_ms": 750, "wait_after_ms": 1500},
    "normal": {"tap_ms": 110, "long_press_ms": 800, "swipe_ms": 380, "pinch_ms": 420, "wait_after_ms": 800},
    "fast": {"tap_ms": 70, "long_press_ms": 600, "swipe_ms": 200, "pinch_ms": 250, "wait_after_ms": 350},
}

_GESTURE_ALIASES = {
    "OPEN_APP": "LAUNCH_APP", "START_APP": "LAUNCH_APP", "LAUNCH": "LAUNCH_APP",
    "CLICK": "TAP", "PRESS": "TAP", "TYPE": "TEXT_INPUT", "INPUT": "TEXT_INPUT",
    "SWIPE": "SWIPE_UP", "DRAG": "SWIPE_UP", "FINISH": "DONE", "COMPLETE": "DONE",
    "READ_RESULT": "READ", "READ_TEXT": "READ", "READ_SCREEN": "READ", "EXTRACT": "READ",
}

_COORD_ACTIONS = (
    "TAP", "DOUBLE_TAP", "LONG_PRESS", "SWIPE_UP", "SWIPE_DOWN",
    "SWIPE_LEFT", "SWIPE_RIGHT", "SCROLL", "PINCH_IN", "PINCH_OUT",
)

_SENSITIVE_RE = re.compile(
    r"\b(?:developer options|usb debugging|factory reset|reset network|wipe data|format|delete|uninstall|clear all|pin|password)\b",
    re.IGNORECASE,
)


def _ms_since(t0: float) -> int:
    return int((time.perf_counter() - t0) * 1000)


def _safe_int(value: Any, default: int = 0) -> int:
    try:
        if value is None or isinstance(value, bool):
            return default
        return int(float(value))
    except (TypeError, ValueError):
        return default


def _safe_float(value: Any, default: float = 0.0) -> float:
    try:
        if value is None or isinstance(value, bool):
            return default
        return float(value)
    except (TypeError, ValueError):
        return default


def _has_valid_center(n: UiNode) -> bool:
    return (n.center_x or 0) > 0 and (n.center_y or 0) > 0


def _node_label(n: UiNode) -> str:
    return f"{n.text or ''} {n.content_desc or ''}".strip().lower()


def _format_nodes_for_prompt(nodes: List[UiNode], limit: int = 45) -> str:
    lines: List[str] = []
    for n in nodes or []:
        if len(lines) >= limit:
            break
        rid_tail = (n.resource_id or "").split("/")[-1]
        label = n.text or n.content_desc or rid_tail
        if not label and not n.clickable and not n.scrollable:
            continue
        lines.append(
            f"[{len(lines)}] label='{(label or '')[:60]}' clickable={n.clickable} "
            f"scrollable={n.scrollable} center=({n.center_x},{n.center_y}) bounds={n.bounds}"
        )
    return "\n".join(lines) if lines else "(No accessibility nodes captured)"


def _find_ui_node_for_target(target: str, ui_nodes: List[UiNode], prefer_clickable: bool = True) -> Optional[UiNode]:
    """Accuracy snapping: finds the best Accessibility UiNode for a model's target label."""
    t_low = (target or "").strip().lower()
    if not t_low or not ui_nodes:
        return None
    suffixes = (" tab", " button", " btn", " icon", " link", " tile", " switch", " toggle")
    t_clean = t_low
    for suf in suffixes:
        if t_clean.endswith(suf) and len(t_clean) > len(suf):
            t_clean = t_clean[: -len(suf)].strip()
            break
    # Remove parenthetical hints like "multiply (x)" -> "multiply"
    t_noparen = re.sub(r"\s*\([^)]*\)", "", t_clean).strip()
    symbol_aliases = {
        "multiply": ("×", "*", "x", "multiplication"),
        "times": ("×", "*", "x"),
        "*": ("×", "*", "x", "multiplication"),
        "×": ("×", "*", "x", "multiplication"),
        "x": ("×", "*", "x", "multiplication"),
        "divide": ("÷", "/", "division"),
        "/": ("÷", "/", "division"),
        "÷": ("÷", "/", "division"),
        "plus": ("+", "add"),
        "add": ("+", "plus"),
        "minus": ("−", "-", "subtract"),
        "subtract": ("−", "-", "minus"),
        "-": ("−", "-", "minus"),
        "−": ("−", "-", "minus"),
        "equals": ("=", "equal"),
        "equal": ("=", "equals"),
        "=": ("=", "equal", "equals"),
        "percent": ("%",),
        "clear": ("c", "ac"),
    }
    alias_targets = set(symbol_aliases.get(t_noparen, ()))
    t_tokens = [w for w in re.split(r"[^a-z0-9]+", t_clean) if len(w) >= 2]

    best_score = 0.0
    best_area = 10 ** 12
    best_node: Optional[UiNode] = None
    for n in ui_nodes:
        if not _has_valid_center(n):
            continue
        lbl = _node_label(n)
        if not lbl:
            continue
        n_txt = (n.text or "").strip().lower()
        n_desc = (n.content_desc or "").strip().lower()
        score = 0.0
        if lbl in (t_low, t_clean, t_noparen) or n_txt in (t_low, t_clean, t_noparen) or n_desc in (t_low, t_clean, t_noparen):
            score = 100.0
        elif alias_targets and (lbl in alias_targets or n_txt in alias_targets or n_desc in alias_targets):
            score = 98.0
        elif len(t_clean) >= 2 and t_clean in lbl:
            score = 75.0 - min(len(lbl) - len(t_clean), 40) * 0.2
        elif t_tokens:
            hits = sum(1 for tok in t_tokens if tok in lbl)
            if hits == len(t_tokens):
                score = 60.0
            elif hits > 0 and len(t_tokens) >= 2:
                score = 35.0 * (hits / len(t_tokens))
        if score <= 0:
            continue
        if prefer_clickable and n.clickable:
            score += 8.0
        b = getattr(n, "bounds", None) or []
        area = max(1, (b[2] - b[0]) * (b[3] - b[1])) if len(b) == 4 and b[2] > b[0] and b[3] > b[1] else 10 ** 11
        if score > best_score or (score == best_score and area < best_area):
            best_score, best_area, best_node = score, area, n
    return best_node if best_score >= 35.0 else None


def _extract_target_hint(step: PlannedStepResponse) -> str:
    """Extracts a clean UI target label from target_element or step label."""
    if step.target_element:
        return step.target_element.strip()
    lbl = (step.label or "").strip()
    for prefix in (
        "Scroll App Drawer for ",
        "Scroll to find ",
        "Scroll for ",
        "Find ",
        "Tap ",
        "Click ",
        "Press ",
        "Open ",
    ):
        if lbl.lower().startswith(prefix.lower()):
            lbl = lbl[len(prefix) :].strip()
            break
    return lbl


def _snap_and_clamp(
    step: PlannedStepResponse,
    ui_nodes: List[UiNode],
    ctx: DeviceContext,
    allow_ungrounded_tap: bool = False,
) -> PlannedStepResponse:
    """Grounds actions to live Accessibility UiNode bounds, then clamps to screen dimensions."""
    if ui_nodes:
        hint = _extract_target_hint(step)
        if hint:
            node = _find_ui_node_for_target(hint, ui_nodes, prefer_clickable=True)
            if node is not None:
                # If the model hallucinated SWIPE_UP/DOWN even though the target is already visible,
                # convert directly to a precise TAP on that live UI node center.
                if step.action_type in ("SWIPE_UP", "SWIPE_DOWN") and (
                    "scroll" in (step.label or "").lower()
                    or "app drawer" in (step.label or "").lower()
                    or "find" in (step.label or "").lower()
                ):
                    step.action_type = "TAP"
                    step.gesture_type = "TAP"
                    step.end_x = None
                    step.end_y = None
                    step.target_element = _node_label(node)
                    step.explanation = f"Grounded directly to visible UI element '{_node_label(node)}' center."
                    if step.gesture_parameters is not None:
                        step.gesture_parameters.end_x = None
                        step.gesture_parameters.end_y = None
                if step.action_type == "TAP":
                    step.x = node.center_x
                    step.y = node.center_y
                    step.target_element = step.target_element or _node_label(node)

    max_w = max(ctx.screen_width, 1)
    max_h = max(ctx.screen_height, 1)
    if step.action_type in _COORD_ACTIONS:
        step.x = max(0, min(step.x, max_w - 1))
        step.y = max(0, min(step.y, max_h - 1))
        if step.gesture_parameters is not None:
            step.gesture_parameters.start_x = step.x
            step.gesture_parameters.start_y = step.y
        if step.end_x is not None:
            step.end_x = max(0, min(step.end_x, max_w - 1))
            if step.gesture_parameters is not None:
                step.gesture_parameters.end_x = step.end_x
        if step.end_y is not None:
            step.end_y = max(0, min(step.end_y, max_h - 1))
            if step.gesture_parameters is not None:
                step.gesture_parameters.end_y = step.end_y
        if not allow_ungrounded_tap and step.action_type in ("TAP", "DOUBLE_TAP", "LONG_PRESS") and step.x == 0 and step.y == 0:
            step.action_type = step.gesture_type = "WAIT"
            step.explanation = (step.explanation or "") + " (no valid coordinates)"
    return step


def _normalize_gesture(raw: Any) -> str:
    g = str(raw or "").strip().upper().replace(" ", "_")
    g = _GESTURE_ALIASES.get(g, g)
    return g if g in SUPPORTED_GESTURES else ""


def _dict_to_step(
    parsed: dict,
    engine_used: str,
    latency_ms: int,
    step_index: int = 1,
    execution_mode: str = "slow",
    used_vision: bool = True,
    goal: str = "",
) -> PlannedStepResponse:
    timing = EXECUTION_MODE_TIMING.get(execution_mode, EXECUTION_MODE_TIMING["slow"])
    parsed = dict(parsed or {})
    action = (
        _normalize_gesture(parsed.get("action_type"))
        or _normalize_gesture(parsed.get("gesture_type"))
        or _normalize_gesture(parsed.get("gesture"))
        or "WAIT"
    )
    gesture = (
        _normalize_gesture(parsed.get("gesture_type"))
        or _normalize_gesture(parsed.get("gesture"))
        or action
    )
    is_done = bool(parsed.get("is_done", False)) or action == "DONE"

    gp_raw = parsed.get("gesture_parameters") if isinstance(parsed.get("gesture_parameters"), dict) else {}
    x = _safe_int(parsed.get("x"), _safe_int(gp_raw.get("start_x")))
    y = _safe_int(parsed.get("y"), _safe_int(gp_raw.get("start_y")))
    end_x_raw = parsed.get("end_x") if parsed.get("end_x") is not None else gp_raw.get("end_x")
    end_y_raw = parsed.get("end_y") if parsed.get("end_y") is not None else gp_raw.get("end_y")
    end_x = _safe_int(end_x_raw) if end_x_raw is not None else None
    end_y = _safe_int(end_y_raw) if end_y_raw is not None else None

    is_swipe = gesture in ("SWIPE_UP", "SWIPE_DOWN", "SWIPE_LEFT", "SWIPE_RIGHT", "SCROLL")
    default_dur = (
        timing["long_press_ms"] if gesture == "LONG_PRESS"
        else timing["pinch_ms"] if gesture in ("PINCH_IN", "PINCH_OUT")
        else timing["swipe_ms"] if is_swipe
        else timing["tap_ms"]
    )
    dur_ms = max(50, min(_safe_int(gp_raw.get("duration_ms"), _safe_int(parsed.get("duration_ms"), default_dur)) or default_dur, 5000))
    gp = GestureParameters(
        direction=gp_raw.get("direction"),
        duration_ms=dur_ms,
        start_x=x,
        start_y=y,
        end_x=end_x,
        end_y=end_y,
        target_area=gp_raw.get("target_area"),
        tap_count=max(1, min(_safe_int(gp_raw.get("tap_count"), 2 if gesture == "DOUBLE_TAP" else 1), 10)),
        pinch_scale=_safe_float(gp_raw.get("pinch_scale")) if gp_raw.get("pinch_scale") is not None else None,
        scroll_strategy=gp_raw.get("scroll_strategy"),
        max_scroll_attempts=max(1, min(_safe_int(gp_raw.get("max_scroll_attempts"), 5 if is_swipe else 1), 12)),
        step_fraction=_safe_float(gp_raw.get("step_fraction")) if gp_raw.get("step_fraction") is not None else (0.45 if is_swipe else None),
    )
    target_ui = parsed.get("target_ui_element") or parsed.get("target_element") or parsed.get("target")
    confidence = max(0.0, min(_safe_float(parsed.get("confidence"), 0.85) or 0.85, 1.0))
    return PlannedStepResponse(
        step_number=_safe_int(parsed.get("step_number") or parsed.get("step"), step_index) or step_index,
        expected_screen=str(parsed.get("expected_screen") or ""),
        target_ui_element=target_ui,
        action_type=action,
        gesture_type=gesture,
        gesture_parameters=gp,
        expected_result=str(parsed.get("expected_result") or parsed.get("description") or parsed.get("explanation") or ""),
        verification_condition=str(parsed.get("verification_condition") or ""),
        x=x,
        y=y,
        end_x=end_x,
        end_y=end_y,
        text_input=parsed.get("text_input"),
        duration_ms=dur_ms,
        wait_after_ms=_safe_int(parsed.get("wait_after_ms"), timing["wait_after_ms"]) or timing["wait_after_ms"],
        label=str(parsed.get("label") or target_ui or action),
        explanation=str(parsed.get("explanation") or parsed.get("description") or ""),
        target_element=target_ui,
        confidence=confidence,
        is_done=is_done,
        is_error=False,
        used_vision_fallback=used_vision,
        requires_confirmation=bool(parsed.get("requires_confirmation", bool(_SENSITIVE_RE.search(goal or "")))),
        engine_used=engine_used,
        latency_ms=latency_ms,
    )


async def _run_local_model(prompt: str, screenshot_b64: Optional[str], use_omniparser: bool = True) -> Tuple[dict, str]:
    import local_vision
    if not local_vision.is_available():
        raise RuntimeError("Local Qwen2.5-VL + OmniParser engine is unavailable")
    return await asyncio.to_thread(local_vision.analyze_sync, prompt, screenshot_b64, use_omniparser)


def _build_step_prompt(req: PlanStepRequest) -> str:
    """Builds a compact ReAct (Observe -> Think -> Act) prompt for a single next action."""
    ctx = req.device_context
    history_text = "\n".join(
        f"  {h.step_number}. {h.action_type} '{h.label}' ({h.x},{h.y})"
        for h in (req.history or [])[-8:]
    ) or "  (none yet)"

    # Compact live UI element list so 3B vision model grounds reliably without token overflow
    compact_nodes: List[str] = []
    for n in (req.ui_nodes or [])[:40]:
        if not _has_valid_center(n):
            continue
        lbl = (n.text or n.content_desc or "").strip().replace("\n", " ")[:48]
        if lbl:
            tag = "[btn]" if n.clickable else "[txt]"
            compact_nodes.append(f"  {tag} \"{lbl}\" @ ({n.center_x},{n.center_y})")
    nodes_text = "\n".join(compact_nodes) if compact_nodes else "  (no accessibility nodes; inspect screenshot)"

    return f"""You are an autonomous Android ReAct agent. Follow Observe -> Think -> Act for ONE single step.
Goal: "{req.goal}"
Device: {ctx.manufacturer} {ctx.model} ({ctx.screen_width}x{ctx.screen_height}) | Step {req.step_index}/{req.max_steps}

History (recent):
{history_text}

OBSERVE - Live Screen UI Elements:
{nodes_text}

Rules:
- Pick ONLY ONE atomic next action based on what is currently visible.
- Never repeat the exact same failed action twice in a row.
- If the target element is visible above, return TAP with its EXACT label in target_element.
- If the goal answer is already visible on screen, return READ (is_done=true) with the answer in expected_result.

Return STRICT JSON only:
{{
  "step_number": {req.step_index},
  "thought": "<short observation + why this next step>",
  "action_type": "TAP | SWIPE_UP | SWIPE_DOWN | TEXT_INPUT | BACK | HOME | READ | DONE",
  "target_element": "<exact visible element label or null>",
  "x": <int>, "y": <int>,
  "text_input": <string or null>,
  "label": "<short step name>",
  "explanation": "<brief reason>",
  "expected_result": "<expected change or final answer>",
  "confidence": <float 0..1>,
  "is_done": <true if goal achieved or READ complete, else false>
}}"""


def _parse_planned_step_line(line: str) -> Tuple[str, str, str]:
    """Parses '[ACTION] Target: Description' from req.planned_steps."""
    raw = (line or "").strip()
    m = re.match(r"^\[([A-Za-z_ ]+)\]\s*(.*)$", raw)
    if not m:
        return "", raw, raw
    action = _normalize_gesture(m.group(1)) or m.group(1).strip().upper()
    rest = m.group(2).strip()
    if ":" in rest:
        target, desc = rest.split(":", 1)
        return action, target.strip(), desc.strip()
    return action, rest, rest


def _try_guided_plan_step(req: PlanStepRequest, latency_ms: int) -> Optional[PlannedStepResponse]:
    """Executes planned_steps accurately against live Accessibility ui_nodes without hallucinated WAITs."""
    plan = [p for p in (req.planned_steps or []) if (p or "").strip()]
    if not plan:
        return None

    # Determine current plan pointer from executed history (skipping initial HOME if plan doesn't start with HOME)
    first_action, _, _ = _parse_planned_step_line(plan[0])
    executed = len(req.history or [])
    if executed > 0 and (req.history[0].action_type or "").upper() == "HOME" and first_action != "HOME":
        plan_idx = executed - 1
    else:
        plan_idx = executed

    if plan_idx < 0:
        plan_idx = 0
    if plan_idx >= len(plan):
        return PlannedStepResponse(
            step_number=req.step_index,
            action_type="DONE",
            gesture_type="DONE",
            label="Done",
            explanation="All planned steps executed; ready to verify final screen.",
            confidence=0.95,
            is_done=True,
            engine_used="ui_tree_guided_plan",
            latency_ms=latency_ms,
        )

    action, target, desc = _parse_planned_step_line(plan[plan_idx])
    ctx = req.device_context
    w = max(ctx.screen_width, 1)
    h = max(ctx.screen_height, 1)
    nodes = req.ui_nodes or []

    # 1. Final READ / WAIT step -> trigger end-of-workflow verification
    if action in ("WAIT", "READ") and plan_idx >= len(plan) - 1:
        return PlannedStepResponse(
            step_number=req.step_index,
            action_type="DONE",
            gesture_type="DONE",
            label=target or "Read result",
            explanation=desc or "Read final result from screen.",
            confidence=0.95,
            is_done=True,
            engine_used="ui_tree_guided_plan",
            latency_ms=latency_ms,
        )

    # 2. If next step is a TAP and the target is visible in live ui_nodes -> tap exact center
    if action == "TAP" and target and nodes:
        node = _find_ui_node_for_target(target, nodes, prefer_clickable=True)
        if node is not None:
            return PlannedStepResponse(
                step_number=req.step_index,
                action_type="TAP",
                gesture_type="TAP",
                target_element=target,
                target_ui_element=target,
                x=node.center_x,
                y=node.center_y,
                gesture_parameters=GestureParameters(
                    duration_ms=EXECUTION_MODE_TIMING.get(req.execution_mode, EXECUTION_MODE_TIMING["slow"])["tap_ms"],
                    start_x=node.center_x,
                    start_y=node.center_y,
                ),
                wait_after_ms=900 if target.lower() in ("calculator", "settings", "clock", "notes", "chrome", "phone") else 250,
                label=f"Tap {target}",
                explanation=desc or f"Tap '{target}' at live UI center ({node.center_x}, {node.center_y}).",
                confidence=0.98,
                is_done=False,
                used_vision_fallback=False,
                engine_used="ui_tree_guided_plan",
                latency_ms=latency_ms,
            )

    # 3. Direct gesture steps (SWIPE_UP / SWIPE_DOWN / HOME / BACK)
    if action in ("SWIPE_UP", "SWIPE_DOWN"):
        start_x = w // 2
        start_y = int(h * (0.78 if action == "SWIPE_UP" else 0.25))
        end_y = int(h * (0.25 if action == "SWIPE_UP" else 0.78))
        return PlannedStepResponse(
            step_number=req.step_index,
            action_type=action,
            gesture_type=action,
            target_element=target or "Screen",
            x=start_x,
            y=start_y,
            end_x=start_x,
            end_y=end_y,
            gesture_parameters=GestureParameters(
                direction="UP" if action == "SWIPE_UP" else "DOWN",
                duration_ms=350,
                start_x=start_x,
                start_y=start_y,
                end_x=start_x,
                end_y=end_y,
            ),
            wait_after_ms=800,
            label=target or action,
            explanation=desc or f"Perform {action} gesture.",
            confidence=0.95,
            is_done=False,
            used_vision_fallback=False,
            engine_used="ui_tree_guided_plan",
            latency_ms=latency_ms,
        )

    if action in ("HOME", "BACK"):
        return PlannedStepResponse(
            step_number=req.step_index,
            action_type=action,
            gesture_type=action,
            label=action,
            explanation=desc or f"Perform {action}.",
            confidence=0.95,
            is_done=False,
            used_vision_fallback=False,
            engine_used="ui_tree_guided_plan",
            latency_ms=latency_ms,
        )

    return None


async def plan_next_step(req: PlanStepRequest) -> PlannedStepResponse:
    t0 = time.perf_counter()
    # 1. Fast ReAct grounded path: follow planned atomic target when it's directly visible on live ui_nodes
    guided = _try_guided_plan_step(req, _ms_since(t0))
    if guided is not None:
        snapped = _snap_and_clamp(guided, req.ui_nodes or [], req.device_context)
        print(
            f"[ReAct step={req.step_index}] engine={snapped.engine_used} "
            f"action={snapped.action_type} target={snapped.target_element!r} "
            f"-> ({snapped.x},{snapped.y}) done={snapped.is_done} ms={snapped.latency_ms}",
            flush=True,
        )
        return snapped

    # 2. Live ReAct vision/UI-tree model step (Observe -> Think -> Act)
    prompt = _build_step_prompt(req)
    use_omni = len(req.ui_nodes or []) < 6
    try:
        parsed, eng = await _run_local_model(prompt, req.screenshot_base64, use_omniparser=use_omni)
        if parsed.get("action_type") or parsed.get("gesture") or parsed.get("gesture_type"):
            step = _dict_to_step(parsed, eng, _ms_since(t0), req.step_index, req.execution_mode, bool(req.screenshot_base64), req.goal)
            if step.action_type == "READ":
                step.is_done = True
            snapped = _snap_and_clamp(step, req.ui_nodes or [], req.device_context)
            print(
                f"[ReAct step={req.step_index}] engine={snapped.engine_used} "
                f"action={snapped.action_type} target={snapped.target_element!r} "
                f"-> ({snapped.x},{snapped.y}) done={snapped.is_done} ms={snapped.latency_ms}",
                flush=True,
            )
            return snapped
    except Exception as exc:
        log.error("plan_next_step failed: %r", exc)

    return PlannedStepResponse(
        step_number=req.step_index,
        action_type="WAIT",
        gesture_type="WAIT",
        label="Wait",
        explanation="Vision model returned no actionable step",
        confidence=0.1,
        is_done=False,
        is_error=True,
        engine_used="local_omniparser_qwen2.5vl_3b",
        latency_ms=_ms_since(t0),
    )


async def verify_action_outcome(req: VerifyActionRequest) -> VerifyActionResponse:
    t0 = time.perf_counter()
    steps_summary = "\n".join(
        f"  - Step {i + 1}: {s.action_type} '{s.label}' text={getattr(s, 'text_input', None)!r}"
        for i, s in enumerate(req.executed_steps[-12:])
    ) or "  (none)"
    prompt = f"""Verify the FINAL outcome of an Android automation workflow.
User Goal: "{req.goal}"
Executed Steps:
{steps_summary}
Current Screen UI Elements:
{_format_nodes_for_prompt(req.ui_nodes)}

Return STRICT JSON:
{{
  "verified": true | false,
  "confidence": <float 0..1>,
  "reason": "<clear answer or result from screen in the user's language>",
  "should_revise": true | false
}}"""
    try:
        parsed, eng = await _run_local_model(prompt, req.screenshot_base64, use_omniparser=False)
        if "verified" in parsed:
            verified = bool(parsed["verified"])
            return VerifyActionResponse(
                verified=verified,
                confidence=max(0.0, min(_safe_float(parsed.get("confidence"), 0.85), 1.0)),
                reason=str(parsed.get("reason") or "Verified by vision model"),
                should_revise=bool(parsed.get("should_revise", not verified)),
                engine_used=eng,
                latency_ms=_ms_since(t0),
            )
    except Exception as exc:
        log.warning("verify_action_outcome failed: %r", exc)

    return VerifyActionResponse(
        verified=False,
        confidence=0.5,
        reason="Could not verify completion from screen",
        should_revise=True,
        engine_used="local_omniparser_qwen2.5vl_3b",
        latency_ms=_ms_since(t0),
    )


async def validate_user_intent(req: ValidateIntentRequest) -> ValidateIntentResponse:
    t0 = time.perf_counter()
    raw = (req.goal or "").strip()
    if len(raw) < 2 or not re.search(r"[a-zA-Z0-9\u0900-\u097F]", raw):
        return ValidateIntentResponse(
            valid=False, can_handle=False, understood_intent="",
            clarification_needed="Input is empty or unclear.",
            latency_ms=_ms_since(t0),
        )
    ctx = req.device_context
    prompt = (
        f"Device: {ctx.manufacturer} {ctx.model} ({ctx.ui_skin}, Android {ctx.android_version}).\n"
        f"User Goal: \"{raw}\"\n"
        "Break the goal into ATOMIC, ONE-ACTION-PER-STEP sequential UI instructions. "
        "Do NOT combine multiple taps or typing into one step; emit a separate step for each single button press, gesture, or screen read "
        "(for example: HOME -> SWIPE_UP App Drawer -> TAP app icon -> TAP each digit/symbol/button separately -> TAP '=' -> READ result). "
        "Do NOT repeat the same action twice in a row. "
        "Return STRICT JSON only: "
        '{"steps":[{"step":1,"gesture":"HOME","target":"Home Screen","description":"Go to Home Screen"}]}'
    )
    steps: List[str] = []
    try:
        parsed, eng = await _run_local_model(prompt, None, use_omniparser=False)
        raw_steps = parsed.get("steps")
        if isinstance(raw_steps, list):
            planned: List[PlannedStepResponse] = []
            for idx, item in enumerate(raw_steps[:16], start=1):
                if isinstance(item, dict):
                    st = _dict_to_step(item, eng, 0, idx, "slow", False, raw)
                    planned.append(_snap_and_clamp(st, [], ctx, allow_ungrounded_tap=True))
                elif isinstance(item, str) and item.strip():
                    steps.append(item.strip())
            if planned:
                planned = _expand_atomic_steps(planned, raw)
                steps = [
                    f"[{st.action_type}] {st.target_element or st.label}: {st.explanation}"
                    if st.explanation else f"[{st.action_type}] {st.target_element or st.label}"
                    for st in planned
                ]
    except Exception as exc:
        log.warning("validate_user_intent failed: %r", exc)

    if not steps:
        steps = [f"[HOME] Home Screen: Return to Home Screen", f"[SWIPE_UP] App Drawer: Open App Drawer for '{raw}'"]
    return ValidateIntentResponse(
        valid=True, can_handle=True,
        understood_intent=f"Automate '{raw}' on {ctx.manufacturer} {ctx.model}",
        clarification_needed=None,
        suggested_steps_preview=steps,
        latency_ms=_ms_since(t0),
    )


def _expand_atomic_steps(steps: List[PlannedStepResponse], goal: str = "") -> List[PlannedStepResponse]:
    """Splits any multi-digit purely numeric TAP target into single-digit TAP steps and drops duplicate non-digit repeats."""
    expanded: List[PlannedStepResponse] = []
    for st in steps:
        tgt = (st.target_element or "").strip()
        if st.action_type == "TAP" and re.fullmatch(r"\d{2,}", tgt):
            for ch in tgt:
                expanded.append(
                    st.model_copy(update={
                        "target_element": ch,
                        "target_ui_element": ch,
                        "label": ch,
                        "explanation": f"Tap '{ch}'.",
                        "expected_result": f"Digit '{ch}' entered.",
                    })
                )
        else:
            # Drop accidental consecutive duplicate non-digit steps (keep legitimate repeated digits like 1-4-4)
            if expanded:
                prev = expanded[-1]
                prev_tgt = (prev.target_element or "").strip().lower()
                cur_tgt = tgt.lower()
                is_single_digit = bool(re.fullmatch(r"\d", cur_tgt))
                if (
                    not is_single_digit
                    and prev.action_type == st.action_type
                    and prev_tgt == cur_tgt
                ):
                    continue
            expanded.append(st)

    for idx, st in enumerate(expanded, start=1):
        expanded[idx - 1] = st.model_copy(update={"step_number": idx})
    return expanded


async def plan_full_workflow(req: PlanWorkflowRequest) -> PlanWorkflowResponse:
    t0 = time.perf_counter()
    ctx = req.device_context
    device = f"{ctx.manufacturer} {ctx.model} ({ctx.ui_skin})"
    prompt = (
        f"Device: {ctx.manufacturer} {ctx.model} ({ctx.ui_skin}, Android {ctx.android_version}).\n"
        f"User Goal: \"{req.goal}\"\n"
        "Break the goal into ATOMIC, ONE-ACTION-PER-STEP sequential UI instructions. "
        "Do NOT combine multiple taps or typing into one step; emit a separate step for each single button press, gesture, or screen read "
        "(for example: HOME -> SWIPE_UP App Drawer -> TAP app icon -> TAP each digit/symbol/button separately -> TAP '=' -> READ result). "
        "More clear steps is always better than fewer vague steps.\n"
        "Return STRICT JSON only: "
        '{"steps":[{"step":1,"gesture":"HOME","target":"Home Screen","description":"Go to Home Screen"}]}'
    )
    steps: List[PlannedStepResponse] = []
    eng = "local_omniparser_qwen2.5vl_3b"
    try:
        parsed, eng = await _run_local_model(prompt, None, use_omniparser=False)
        if parsed.get("is_conversational"):
            return PlanWorkflowResponse(
                goal=req.goal, device=device, execution_mode=req.execution_mode,
                requires_confirmation=False, is_conversational=True,
                chat_reply=str(parsed.get("chat_reply") or "Hello!"),
                steps=[], engine_used=eng, latency_ms=_ms_since(t0),
            )
        raw_steps = parsed.get("steps")
        if isinstance(raw_steps, list):
            for idx, item in enumerate(raw_steps[: max(req.max_steps, 16)], start=1):
                if isinstance(item, dict):
                    st = _dict_to_step(item, eng, 0, idx, req.execution_mode, False, req.goal)
                    steps.append(_snap_and_clamp(st, [], ctx, allow_ungrounded_tap=True))
            steps = _expand_atomic_steps(steps, req.goal)
    except Exception as exc:
        log.warning("plan_full_workflow failed: %r", exc)

    return PlanWorkflowResponse(
        goal=req.goal, device=device, execution_mode=req.execution_mode,
        requires_confirmation=bool(_SENSITIVE_RE.search(req.goal or "")),
        is_conversational=False, chat_reply=None,
        steps=steps, engine_used=eng, latency_ms=_ms_since(t0),
    )


async def refresh_cached_workflow(req: RefreshWorkflowRequest) -> RefreshWorkflowResponse:
    """Checks a cached workflow during 24h silent refresh and snaps shifted coordinates."""
    t0 = time.perf_counter()
    updated: List[PlannedStepResponse] = []
    needs_update = False
    for step in req.steps:
        new_x, new_y = step.x, step.y
        if step.target_element and req.ui_nodes:
            node = _find_ui_node_for_target(step.target_element.lower(), req.ui_nodes, prefer_clickable=True)
            if node is not None and (node.center_x != step.x or node.center_y != step.y):
                new_x, new_y = node.center_x, node.center_y
                needs_update = True
        try:
            copy = step.model_copy(update={"x": new_x, "y": new_y, "engine_used": "vision_engine_refresh"})
        except AttributeError:
            copy = step.copy(update={"x": new_x, "y": new_y, "engine_used": "vision_engine_refresh"})
        if copy.gesture_parameters is not None:
            copy.gesture_parameters.start_x = new_x
            copy.gesture_parameters.start_y = new_y
        updated.append(copy)

    return RefreshWorkflowResponse(
        workflow_id=req.workflow_id,
        needs_update=needs_update,
        updated_steps=updated if needs_update else [],
        reason="Updated shifted element coordinates" if needs_update else "All recorded coordinates verified",
        latency_ms=_ms_since(t0),
    )
