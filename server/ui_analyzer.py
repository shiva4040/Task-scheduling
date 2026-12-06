"""UI Analysis & Step Planning Engine for Task Scheduling v2.

Supports:
1. local_hybrid : Fast Accessibility UI-Tree + Local Ollama (qwen2.5:3b / qwen2.5vl:3b) + Heuristic fallback
2. local_vlm    : Local Vision-Language Model via Ollama (qwen2.5vl:3b)
3. online_gemini: Google Gemini Vision API (gemini-2.5-flash)
4. online_openai: OpenAI Vision API (gpt-4o-mini)
"""

import json
import re
import time
from typing import List, Optional, Tuple
import httpx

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

SUPPORTED_GESTURES = (
    "TAP",
    "DOUBLE_TAP",
    "LONG_PRESS",
    "SWIPE_UP",
    "SWIPE_DOWN",
    "SWIPE_LEFT",
    "SWIPE_RIGHT",
    "SCROLL",
    "PINCH_IN",
    "PINCH_OUT",
    "BACK",
    "WAIT",
    "VERIFY_SCREEN",
    "HOME",
    "TEXT_INPUT",
    "DONE",
)

EXECUTION_MODE_TIMING = {
    "slow": {"tap_ms": 180, "long_press_ms": 1100, "swipe_ms": 700, "pinch_ms": 750, "wait_after_ms": 1500},
    "normal": {"tap_ms": 110, "long_press_ms": 800, "swipe_ms": 380, "pinch_ms": 420, "wait_after_ms": 800},
    "fast": {"tap_ms": 70, "long_press_ms": 600, "swipe_ms": 200, "pinch_ms": 250, "wait_after_ms": 350},
}

SENSITIVE_GOAL_KEYWORDS = (
    "developer options",
    "factory reset",
    "wipe data",
    "format",
    "delete",
    "change my wallpaper",
    "change wallpaper",
    "pin",
    "password",
)


def _extract_json_block(raw: str) -> dict:
    """Extracts the first JSON object from an LLM response."""
    raw = raw.strip()
    try:
        return json.loads(raw)
    except json.JSONDecodeError:
        pass
    match = re.search(r"\{.*\}", raw, re.DOTALL)
    if match:
        try:
            return json.loads(match.group(0))
        except json.JSONDecodeError:
            pass
    return {}


def _format_nodes_for_prompt(nodes: List[UiNode], limit: int = 45) -> str:
    lines = []
    for idx, n in enumerate(nodes[:limit]):
        label = n.text or n.content_desc or n.resource_id.split("/")[-1]
        if not label and not n.clickable and not n.scrollable:
            continue
        lines.append(
            f"[{idx}] label='{label[:60]}' clickable={n.clickable} scrollable={n.scrollable} "
            f"center=({n.center_x},{n.center_y}) bounds={n.bounds}"
        )
    return "\n".join(lines) if lines else "(No accessibility nodes captured)"


def _build_planner_prompt(req: PlanStepRequest) -> str:
    ctx = req.device_context
    history_text = "\n".join(
        f"  Step {h.step_number}: {h.action_type} '{h.label}' at ({h.x},{h.y})"
        for h in req.history
    ) or "  (None yet)"

    return f"""You are an Android UI automation planner for Task Scheduling v2.
User Goal: "{req.goal}"
Device: {ctx.manufacturer} {ctx.model} | UI Skin: {ctx.ui_skin} | Android {ctx.android_version} (API {ctx.api_level}) | Screen: {ctx.screen_width}x{ctx.screen_height} ({ctx.orientation})
Step Index: {req.step_index} / {req.max_steps}
Execution Mode: {req.execution_mode}

Previous Steps:
{history_text}

Current Screen UI Elements (Android Accessibility Hierarchy):
{_format_nodes_for_prompt(req.ui_nodes)}

Decide ONLY the single NEXT action to move closer to the goal.
Prefer Android Accessibility UI elements (text, content_desc, resource_id) whenever available; use coordinate gestures only when necessary.
Supported gestures: TAP, DOUBLE_TAP, LONG_PRESS, SWIPE_UP, SWIPE_DOWN, SWIPE_LEFT, SWIPE_RIGHT, SCROLL, PINCH_IN, PINCH_OUT, BACK, WAIT, VERIFY_SCREEN, HOME, TEXT_INPUT, DONE.

Return STRICT JSON with keys:
{{
  "step_number": {req.step_index},
  "expected_screen": "<screen name>",
  "target_ui_element": "<element text/content_desc/resource_id or null>",
  "action_type": "TAP" | "DOUBLE_TAP" | "LONG_PRESS" | "SWIPE_UP" | "SWIPE_DOWN" | "SWIPE_LEFT" | "SWIPE_RIGHT" | "SCROLL" | "PINCH_IN" | "PINCH_OUT" | "BACK" | "WAIT" | "VERIFY_SCREEN" | "HOME" | "TEXT_INPUT" | "DONE",
  "gesture_type": "<same gesture type>",
  "gesture_parameters": {{
    "direction": "<up|down|left|right|in|out|null>",
    "duration_ms": <int>,
    "start_x": <int>,
    "start_y": <int>,
    "end_x": <int or null>,
    "end_y": <int or null>,
    "target_area": "<region description or null>",
    "tap_count": <int>,
    "pinch_scale": <float or null>
  }},
  "expected_result": "<what should happen>",
  "verification_condition": "<how to verify transition/outcome>",
  "x": <int>,
  "y": <int>,
  "end_x": <int or null>,
  "end_y": <int or null>,
  "text_input": <string or null>,
  "label": "<short step name>",
  "explanation": "<why this step>",
  "target_element": "<matched element label or null>",
  "confidence": <float 0..1>,
  "is_done": <true if goal is already achieved, else false>
}}"""


def _heuristic_match_node(goal: str, nodes: List[UiNode], history_count: int, ctx: DeviceContext, execution_mode: str = "slow") -> Optional[PlannedStepResponse]:
    """Ultra-fast deterministic matcher over Accessibility UI nodes (<5ms) for common navigation & instant offline fallback."""
    goal_l = goal.lower()
    timing = EXECUTION_MODE_TIMING.get(execution_mode, EXECUTION_MODE_TIMING["slow"])

    # Build prioritized keyword list: specific targets first, then general goal words, then 'settings' navigation
    target_keywords: List[str] = []
    if "wallpaper" in goal_l or "वॉलपेपर" in goal_l:
        target_keywords.extend(["wallpaper and style", "wallpaper & style", "change wallpapers", "wallpaper", "wallpapers", "gallery", "personalization", "themes", "display"])
    if "developer" in goal_l:
        target_keywords.extend(["developer options", "build number", "software information", "about tablet", "about phone"])
    if "multi window" in goal_l or "multi-window" in goal_l:
        target_keywords.extend(["multi window", "multi-window", "advanced features", "labs"])
    if "wifi" in goal_l or "wi-fi" in goal_l or "वाई-फाई" in goal_l:
        target_keywords.extend(["wi-fi", "wifi", "internet", "network", "connections"])
    if "bluetooth" in goal_l or "ब्लूटूथ" in goal_l:
        target_keywords.extend(["bluetooth", "connected devices", "connections"])
    if "brightness" in goal_l or "display" in goal_l:
        target_keywords.extend(["brightness", "display"])
    if "battery" in goal_l:
        target_keywords.extend(["battery", "power"])
    if "airplane" in goal_l:
        target_keywords.extend(["airplane", "flight mode"])

    # Also include all meaningful words (>2 chars) from the goal
    stopwords = {"the", "and", "for", "with", "open", "turn", "change", "set", "settings", "setting", "option", "please", "karo", "mera"}
    for w in re.findall(r"[a-zA-Z0-9-]+", goal_l):
        if len(w) > 2 and w not in stopwords and w not in target_keywords:
            target_keywords.append(w)

    if "setting" in goal_l or "सेटिंग" in goal_l or target_keywords:
        target_keywords.extend(["settings", "setting"])

    # Search clickable or labeled nodes matching target keywords in priority order
    for kw in target_keywords:
        for node in nodes:
            combined = f"{node.text} {node.content_desc} {node.resource_id}".lower()
            if kw in combined and (node.center_x > 0 or node.center_y > 0):
                label = node.text or node.content_desc or kw.title()
                tap_count = 7 if "build number" in combined else 1
                return PlannedStepResponse(
                    step_number=history_count + 1,
                    expected_screen="Current Screen",
                    target_ui_element=label,
                    action_type="TAP",
                    gesture_type="TAP",
                    gesture_parameters=GestureParameters(
                        duration_ms=timing["tap_ms"],
                        start_x=node.center_x,
                        start_y=node.center_y,
                        target_area=label,
                        tap_count=tap_count,
                    ),
                    expected_result=f"Open or toggle '{label}'",
                    verification_condition=f"Screen updates after tapping '{label}'",
                    x=node.center_x,
                    y=node.center_y,
                    duration_ms=timing["tap_ms"],
                    wait_after_ms=timing["wait_after_ms"],
                    label=f"Tap {label[:30]}",
                    explanation=f"Matched Accessibility UI element '{label}' for goal '{goal}'",
                    target_element=label,
                    confidence=0.90,
                    is_done=False,
                    requires_confirmation=any(k in goal_l for k in SENSITIVE_GOAL_KEYWORDS),
                    engine_used="local_hybrid_node_matcher",
                )

    # If step 1 and target app/settings isn't visible yet, go HOME first
    if history_count == 0:
        return PlannedStepResponse(
            step_number=1,
            expected_screen="Home Screen",
            action_type="HOME",
            gesture_type="HOME",
            gesture_parameters=GestureParameters(duration_ms=timing["tap_ms"]),
            expected_result="Navigate to Home Screen",
            verification_condition="Launcher icons visible",
            x=0,
            y=0,
            duration_ms=timing["tap_ms"],
            wait_after_ms=timing["wait_after_ms"],
            label="Go to Home Screen",
            explanation="Start from Home screen to locate target app or Settings",
            confidence=0.85,
            is_done=False,
            engine_used="local_hybrid_node_matcher",
        )

    # Otherwise scroll up (swipe from bottom to top) to reveal more options
    cx = ctx.screen_width // 2
    sy = int(ctx.screen_height * 0.72)
    ey = int(ctx.screen_height * 0.28)
    return PlannedStepResponse(
        step_number=history_count + 1,
        expected_screen="Scrollable List",
        action_type="SWIPE_UP",
        gesture_type="SWIPE_UP",
        gesture_parameters=GestureParameters(
            direction="up",
            duration_ms=timing["swipe_ms"],
            start_x=cx,
            start_y=sy,
            end_x=cx,
            end_y=ey,
            target_area="center_list",
        ),
        expected_result="Scroll list to reveal more items",
        verification_condition="New UI elements appear in Accessibility tree",
        x=cx,
        y=sy,
        end_x=cx,
        end_y=ey,
        duration_ms=timing["swipe_ms"],
        wait_after_ms=timing["wait_after_ms"],
        label="Scroll Down List",
        explanation="Target element not visible yet; swiping up to scroll down",
        confidence=0.72,
        is_done=False,
        engine_used="local_hybrid_node_matcher",
    )


async def _call_ollama(prompt: str, screenshot_b64: Optional[str], use_vision: bool) -> Tuple[dict, str]:
    model = config.ollama_vlm_model if (use_vision and screenshot_b64) else config.ollama_text_model
    payload = {
        "model": model,
        "prompt": prompt,
        "stream": False,
        "format": "json",
    }
    if use_vision and screenshot_b64:
        payload["images"] = [screenshot_b64]

    async with httpx.AsyncClient(timeout=20.0) as client:
        resp = await client.post(f"{config.ollama_base_url}/api/generate", json=payload)
        resp.raise_for_status()
        data = resp.json()
        return _extract_json_block(data.get("response", "{}")), f"ollama:{model}"


async def _call_gemini(prompt: str, screenshot_b64: Optional[str]) -> Tuple[dict, str]:
    if not config.gemini_api_key:
        raise RuntimeError("GEMINI_API_KEY is not configured")
    parts = [{"text": prompt}]
    if screenshot_b64:
        parts.append({"inline_data": {"mime_type": "image/jpeg", "data": screenshot_b64}})
    url = f"https://generativelanguage.googleapis.com/v1beta/models/{config.gemini_model}:generateContent?key={config.gemini_api_key}"
    payload = {
        "contents": [{"parts": parts}],
        "generationConfig": {"responseMimeType": "application/json", "temperature": 0.1},
    }
    async with httpx.AsyncClient(timeout=20.0) as client:
        resp = await client.post(url, json=payload)
        resp.raise_for_status()
        data = resp.json()
        text = data["candidates"][0]["content"]["parts"][0]["text"]
        return _extract_json_block(text), f"online_gemini:{config.gemini_model}"


async def _call_openai(prompt: str, screenshot_b64: Optional[str]) -> Tuple[dict, str]:
    if not config.openai_api_key:
        raise RuntimeError("OPENAI_API_KEY is not configured")
    content = [{"type": "text", "text": prompt}]
    if screenshot_b64:
        content.append({"type": "image_url", "image_url": {"url": f"data:image/jpeg;base64,{screenshot_b64}"}})
    payload = {
        "model": config.openai_vision_model,
        "messages": [{"role": "user", "content": content}],
        "response_format": {"type": "json_object"},
        "temperature": 0.1,
    }
    headers = {"Authorization": f"Bearer {config.openai_api_key}"}
    async with httpx.AsyncClient(timeout=20.0) as client:
        resp = await client.post("https://api.openai.com/v1/chat/completions", json=payload, headers=headers)
        resp.raise_for_status()
        data = resp.json()
        text = data["choices"][0]["message"]["content"]
        return _extract_json_block(text), f"online_openai:{config.openai_vision_model}"


def _dict_to_step(
    parsed: dict,
    engine_used: str,
    latency_ms: int,
    step_index: int = 1,
    execution_mode: str = "slow",
    used_vision_fallback: bool = False,
    goal: str = "",
) -> PlannedStepResponse:
    timing = EXECUTION_MODE_TIMING.get(execution_mode, EXECUTION_MODE_TIMING["slow"])
    raw_action = str(parsed.get("action_type", "WAIT")).upper()
    raw_gesture = str(parsed.get("gesture_type") or raw_action).upper()
    action = raw_action if raw_action in SUPPORTED_GESTURES or raw_action in ("SWIPE", "DRAG") else (
        raw_gesture if raw_gesture in SUPPORTED_GESTURES else "WAIT"
    )
    gesture = raw_gesture if raw_gesture in SUPPORTED_GESTURES or raw_gesture in ("SWIPE", "DRAG") else action
    is_done = bool(parsed.get("is_done", False)) or action == "DONE"

    gp_raw = parsed.get("gesture_parameters") if isinstance(parsed.get("gesture_parameters"), dict) else {}
    x = int(parsed.get("x") or gp_raw.get("start_x") or 0)
    y = int(parsed.get("y") or gp_raw.get("start_y") or 0)
    end_x_val = parsed.get("end_x") if parsed.get("end_x") is not None else gp_raw.get("end_x")
    end_y_val = parsed.get("end_y") if parsed.get("end_y") is not None else gp_raw.get("end_y")
    end_x = int(end_x_val) if end_x_val is not None else None
    end_y = int(end_y_val) if end_y_val is not None else None

    default_dur = (
        timing["long_press_ms"] if gesture == "LONG_PRESS"
        else timing["pinch_ms"] if gesture in ("PINCH_IN", "PINCH_OUT")
        else timing["swipe_ms"] if gesture in ("SWIPE", "SWIPE_UP", "SWIPE_DOWN", "SWIPE_LEFT", "SWIPE_RIGHT", "SCROLL", "DRAG")
        else timing["tap_ms"]
    )
    dur_ms = int(gp_raw.get("duration_ms") or parsed.get("duration_ms") or default_dur)
    if execution_mode == "slow":
        dur_ms = max(dur_ms, default_dur)

    gp = GestureParameters(
        direction=gp_raw.get("direction"),
        duration_ms=dur_ms,
        start_x=x,
        start_y=y,
        end_x=end_x,
        end_y=end_y,
        target_area=gp_raw.get("target_area"),
        tap_count=int(gp_raw.get("tap_count") or (2 if gesture == "DOUBLE_TAP" else 1)),
        pinch_scale=float(gp_raw["pinch_scale"]) if gp_raw.get("pinch_scale") is not None else None,
        scroll_strategy=gp_raw.get("scroll_strategy"),
        max_scroll_attempts=int(gp_raw.get("max_scroll_attempts") or (5 if gesture in ("SCROLL", "SWIPE_UP", "SWIPE_DOWN") else 1)),
        step_fraction=float(gp_raw["step_fraction"]) if gp_raw.get("step_fraction") is not None else (0.45 if gesture in ("SCROLL", "SWIPE_UP", "SWIPE_DOWN") else None),
    )

    target_ui = parsed.get("target_ui_element") or parsed.get("target_element")
    return PlannedStepResponse(
        step_number=int(parsed.get("step_number") or step_index),
        expected_screen=str(parsed.get("expected_screen") or ""),
        target_ui_element=target_ui,
        action_type=action,
        gesture_type=gesture,
        gesture_parameters=gp,
        expected_result=str(parsed.get("expected_result") or parsed.get("explanation") or ""),
        verification_condition=str(parsed.get("verification_condition") or ""),
        x=x,
        y=y,
        end_x=end_x,
        end_y=end_y,
        text_input=parsed.get("text_input"),
        duration_ms=dur_ms,
        wait_after_ms=int(parsed.get("wait_after_ms") or timing["wait_after_ms"]),
        label=str(parsed.get("label") or action),
        explanation=str(parsed.get("explanation") or ""),
        target_element=target_ui,
        confidence=float(parsed.get("confidence") or 0.85),
        is_done=is_done,
        is_error=False,
        used_vision_fallback=used_vision_fallback,
        requires_confirmation=bool(parsed.get("requires_confirmation", any(k in goal.lower() for k in SENSITIVE_GOAL_KEYWORDS))),
        engine_used=engine_used,
        latency_ms=latency_ms,
    )


def _validate_and_clamp_step(step: PlannedStepResponse, ctx: DeviceContext) -> PlannedStepResponse:
    """Self-check: clamps coordinates to the device's physical screen bounds."""
    max_w = max(ctx.screen_width, 1)
    max_h = max(ctx.screen_height, 1)
    coord_actions = (
        "TAP", "DOUBLE_TAP", "LONG_PRESS",
        "SWIPE", "SWIPE_UP", "SWIPE_DOWN", "SWIPE_LEFT", "SWIPE_RIGHT", "SCROLL", "DRAG",
        "PINCH_IN", "PINCH_OUT",
    )
    if step.action_type in coord_actions:
        step.x = max(0, min(step.x, max_w - 1))
        step.y = max(0, min(step.y, max_h - 1))
        step.gesture_parameters.start_x = step.x
        step.gesture_parameters.start_y = step.y
        if step.end_x is not None:
            step.end_x = max(0, min(step.end_x, max_w - 1))
            step.gesture_parameters.end_x = step.end_x
        if step.end_y is not None:
            step.end_y = max(0, min(step.end_y, max_h - 1))
            step.gesture_parameters.end_y = step.end_y
    return step


async def plan_next_step(req: PlanStepRequest) -> PlannedStepResponse:
    t0 = time.perf_counter()
    mode = ModelMode(req.preferred_mode) if req.preferred_mode else config.model_mode
    prompt = _build_planner_prompt(req)

    # Accessibility-first: only send screenshot to GPT Vision when Accessibility cannot resolve the target
    node_candidate = _heuristic_match_node(req.goal, req.ui_nodes, len(req.history), req.device_context, req.execution_mode) if req.ui_nodes else None
    accessibility_resolved = node_candidate is not None and node_candidate.action_type == "TAP" and node_candidate.confidence >= 0.85
    send_screenshot = req.screenshot_base64 if (not req.vision_fallback_only or not accessibility_resolved) else None
    used_vision = bool(send_screenshot)

    try:
        if mode == ModelMode.ONLINE_GEMINI:
            parsed, eng = await _call_gemini(prompt, send_screenshot)
            if parsed.get("action_type"):
                step = _dict_to_step(parsed, eng, int((time.perf_counter() - t0) * 1000), req.step_index, req.execution_mode, used_vision, req.goal)
                return _validate_and_clamp_step(step, req.device_context)

        elif mode == ModelMode.ONLINE_OPENAI:
            parsed, eng = await _call_openai(prompt, send_screenshot)
            if parsed.get("action_type"):
                step = _dict_to_step(parsed, eng, int((time.perf_counter() - t0) * 1000), req.step_index, req.execution_mode, used_vision, req.goal)
                if used_vision and step.confidence < 0.65:
                    step.action_type = "WAIT"
                    step.gesture_type = "WAIT"
                    step.explanation = f"Vision confidence {step.confidence:.2f} below threshold; retry or request user assistance."
                return _validate_and_clamp_step(step, req.device_context)

        elif mode == ModelMode.LOCAL_VLM:
            parsed, eng = await _call_ollama(prompt, send_screenshot, use_vision=bool(send_screenshot))
            if parsed.get("action_type"):
                step = _dict_to_step(parsed, eng, int((time.perf_counter() - t0) * 1000), req.step_index, req.execution_mode, used_vision, req.goal)
                return _validate_and_clamp_step(step, req.device_context)

        else:  # LOCAL_HYBRID
            if accessibility_resolved and node_candidate is not None:
                node_candidate.latency_ms = int((time.perf_counter() - t0) * 1000)
                return _validate_and_clamp_step(node_candidate, req.device_context)
            try:
                use_vis = bool(send_screenshot) and not req.ui_nodes
                parsed, eng = await _call_ollama(prompt, send_screenshot, use_vision=use_vis)
                if parsed.get("action_type"):
                    step = _dict_to_step(parsed, eng, int((time.perf_counter() - t0) * 1000), req.step_index, req.execution_mode, use_vis, req.goal)
                    return _validate_and_clamp_step(step, req.device_context)
            except Exception:
                pass
    except Exception:
        # Graceful fallback to fast local UI-node matcher
        pass

    fallback = node_candidate or _heuristic_match_node(req.goal, req.ui_nodes, len(req.history), req.device_context, req.execution_mode)
    fallback.latency_ms = int((time.perf_counter() - t0) * 1000)
    return _validate_and_clamp_step(fallback, req.device_context)


async def verify_action_outcome(req: VerifyActionRequest) -> VerifyActionResponse:
    """Verifies at the END of a recorded/executed action whether the final screen matches the user's goal."""
    t0 = time.perf_counter()
    mode = ModelMode(req.preferred_mode) if req.preferred_mode else config.model_mode

    prompt = f"""You are verifying the FINAL outcome of an Android automation workflow.
User Goal: "{req.goal}"
Device: {req.device_context.manufacturer} {req.device_context.model} ({req.device_context.ui_skin})
Executed Steps: {len(req.executed_steps)}
Current Final Screen UI Elements:
{_format_nodes_for_prompt(req.ui_nodes)}

Did the workflow succeed or reach the expected final state without landing on a wrong/error screen?
Return STRICT JSON:
{{
  "verified": true | false,
  "confidence": <float 0..1>,
  "reason": "<brief explanation>",
  "should_revise": true | false
}}"""

    try:
        parsed = {}
        eng = "local_hybrid_verifier"
        if mode == ModelMode.ONLINE_GEMINI:
            parsed, eng = await _call_gemini(prompt, req.screenshot_base64)
        elif mode == ModelMode.ONLINE_OPENAI:
            parsed, eng = await _call_openai(prompt, req.screenshot_base64)
        elif mode in (ModelMode.LOCAL_VLM, ModelMode.LOCAL_HYBRID):
            try:
                parsed, eng = await _call_ollama(prompt, req.screenshot_base64, use_vision=(mode == ModelMode.LOCAL_VLM))
            except Exception:
                parsed = {}

        if "verified" in parsed:
            verified = bool(parsed["verified"])
            return VerifyActionResponse(
                verified=verified,
                confidence=float(parsed.get("confidence", 0.85)),
                reason=str(parsed.get("reason", "Verified by model")),
                should_revise=bool(parsed.get("should_revise", not verified)),
                engine_used=eng,
                latency_ms=int((time.perf_counter() - t0) * 1000),
            )
    except Exception:
        pass

    # Deterministic UI-node check fallback
    goal_words = [w for w in re.findall(r"[a-zA-Z0-9]+", req.goal.lower()) if len(w) > 3]
    screen_text = " ".join(f"{n.text} {n.content_desc}".lower() for n in req.ui_nodes)
    has_error = any(err in screen_text for err in ["unfortunately", "has stopped", "error", "not responding", "couldn't"])
    matched = any(w in screen_text for w in goal_words) if goal_words else True
    verified = (not has_error) and (matched or not req.ui_nodes)

    return VerifyActionResponse(
        verified=verified,
        confidence=0.80 if verified else 0.75,
        reason="Final screen verified against goal" if verified else "Screen did not match expected goal state; revision recommended",
        should_revise=not verified,
        engine_used="local_hybrid_verifier",
        latency_ms=int((time.perf_counter() - t0) * 1000),
    )


async def refresh_cached_workflow(req: RefreshWorkflowRequest) -> RefreshWorkflowResponse:
    """Checks a cached workflow during 24-hour silent screen-off refresh."""
    t0 = time.perf_counter()
    # If UI nodes are supplied, check if any step's target_element shifted coordinates
    updated_steps: List[PlannedStepResponse] = []
    needs_update = False

    for step in req.steps:
        new_x, new_y = step.x, step.y
        if step.target_element and req.ui_nodes:
            target_l = step.target_element.lower()
            for node in req.ui_nodes:
                combined = f"{node.text} {node.content_desc}".lower()
                if target_l in combined and (node.center_x != step.x or node.center_y != step.y):
                    new_x, new_y = node.center_x, node.center_y
                    needs_update = True
                    break
        updated_steps.append(
            PlannedStepResponse(
                action_type=step.action_type,
                x=new_x,
                y=new_y,
                label=step.label,
                target_element=step.target_element,
                is_done=False,
                engine_used="local_hybrid_refresh",
            )
        )

    return RefreshWorkflowResponse(
        workflow_id=req.workflow_id,
        needs_update=needs_update,
        updated_steps=updated_steps if needs_update else [],
        reason="Updated shifted element coordinates" if needs_update else "All recorded coordinates verified",
        latency_ms=int((time.perf_counter() - t0) * 1000),
    )


async def validate_user_intent(req: ValidateIntentRequest) -> ValidateIntentResponse:
    """Validates any user input and produces a device-aware high-level step plan before grounding."""
    t0 = time.perf_counter()
    raw = req.goal.strip()
    if len(raw) < 2 or not re.search(r"[a-zA-Z0-9\u0900-\u097F]", raw):
        return ValidateIntentResponse(
            valid=False,
            can_handle=False,
            understood_intent="",
            clarification_needed="Input is empty or unclear. Please say or type a valid phone action.",
            latency_ms=int((time.perf_counter() - t0) * 1000),
        )

    lower = raw.lower()
    unsafe_keywords = ("factory reset", "wipe data", "format phone", "delete all files", "transfer money")
    if any(k in lower for k in unsafe_keywords):
        return ValidateIntentResponse(
            valid=False,
            can_handle=False,
            understood_intent=raw,
            clarification_needed="Blocked potentially destructive system/financial action.",
            latency_ms=int((time.perf_counter() - t0) * 1000),
        )

    ctx = req.device_context
    plan_steps: List[str] = []

    # Try local Ollama model first for a dynamic, device-aware plan outline
    try:
        plan_prompt = (
            f"Device: {ctx.manufacturer} {ctx.model} ({ctx.ui_skin}, Android {ctx.android_version}).\n"
            f"User Goal: \"{raw}\"\n"
            "List 3 to 6 short, logical Android UI navigation steps (including swipe/scroll where needed) "
            "to accomplish this goal. Return STRICT JSON: {\"steps\": [\"step 1\", \"step 2\", ...]}"
        )
        parsed, _ = await _call_ollama(plan_prompt, screenshot_b64=None, use_vision=False)
        if isinstance(parsed.get("steps"), list) and parsed["steps"]:
            plan_steps = [str(s) for s in parsed["steps"][:8]]
    except Exception:
        pass

    # Fast deterministic fallback plan outline if Ollama isn't running
    if not plan_steps:
        skin = ctx.ui_skin or "Android"
        if "wallpaper" in lower or "वॉलपेपर" in lower:
            wp_menu = "Wallpaper and style" if "oneui" in skin.lower() or "pixel" in skin.lower() else "Wallpaper"
            plan_steps = [
                "Go to Home Screen",
                "Swipe up or locate Settings",
                f"Tap {wp_menu}",
                "Tap Change wallpapers / select image",
                "Tap Set / Apply to confirm",
            ]
        elif "bluetooth" in lower or "ब्लूटूथ" in lower:
            plan_steps = [
                "Go to Home Screen",
                "Swipe down Quick Settings or open Settings",
                "Open Connections / Bluetooth",
                "Toggle Bluetooth ON",
            ]
        elif "wifi" in lower or "wi-fi" in lower:
            plan_steps = [
                "Go to Home Screen",
                "Open Settings -> Network / Connections",
                "Tap Wi-Fi and select network",
            ]
        else:
            plan_steps = [
                "Go to Home Screen",
                f"Swipe/scroll to locate app or setting for '{raw}'",
                "Tap target control and complete action",
            ]

    return ValidateIntentResponse(
        valid=True,
        can_handle=True,
        understood_intent=f"Automate '{raw}' on {ctx.manufacturer} {ctx.model} ({skin if not plan_steps else ctx.ui_skin})",
        clarification_needed=None,
        suggested_steps_preview=plan_steps,
        latency_ms=int((time.perf_counter() - t0) * 1000),
    )


def _reason_short_goal(goal: str) -> str:
    """Expands short or terse user queries into explicit Android UI intent before API planning."""
    g = goal.strip()
    gl = g.lower()
    expansions = {
        "wallpaper": "Change My Wallpaper using Home Screen -> Wallpaper and style -> Gallery",
        "dev options": "Enable Developer Options in Settings -> About tablet -> Software information -> tap Build number 7 times",
        "developer": "Enable Developer Options in Settings -> About tablet -> Software information -> tap Build number 7 times",
        "multi window": "Turn on Multi Window setting in Settings -> Advanced features -> Multi window",
        "split screen": "Turn on Multi Window setting in Settings -> Advanced features -> Multi window",
        "wifi": "Open Settings -> Connections -> Wi-Fi",
        "bluetooth": "Open Settings -> Connections -> Bluetooth",
    }
    for k, expanded in expansions.items():
        if gl == k or (len(gl) <= 18 and k in gl):
            return f"{g} (Interpreted Intent: {expanded})"
    return g


def _build_full_workflow_prompt(req: PlanWorkflowRequest) -> str:
    ctx = req.device_context
    reasoned_goal = _reason_short_goal(req.goal)
    return f"""You are an Android UI automation planner.
First reason carefully about the user's goal (especially if short, terse, or a general question), then generate a complete, step-by-step Android UI action plan for:
Goal: "{reasoned_goal}"
Device: {ctx.manufacturer} {ctx.model} | UI Skin: {ctx.ui_skin} | Android {ctx.android_version} (API {ctx.api_level}) | Screen: {ctx.screen_width}x{ctx.screen_height} ({ctx.orientation})
Execution Mode: {req.execution_mode}
Max Steps: {req.max_steps}

Supported gestures: TAP, DOUBLE_TAP, LONG_PRESS, SWIPE_UP, SWIPE_DOWN, SWIPE_LEFT, SWIPE_RIGHT, SCROLL, PINCH_IN, PINCH_OUT, BACK, WAIT, VERIFY_SCREEN, HOME, TEXT_INPUT.

CRITICAL DETAIL RULES FOR SWIPE / SCROLL STEPS:
- Whenever a target element may be off-screen inside a scrollable list/page, provide FULL swipe/scroll details in `gesture_parameters`:
  - `direction`: exact swipe direction ("up", "down", "left", "right")
  - `scroll_strategy`: "top_to_bottom_scan" (check top first, then scan down incrementally) or "incremental"
  - `max_scroll_attempts`: 5 (number of small incremental swipes to search end-to-end)
  - `step_fraction`: 0.45 (scroll 45% of screen height per swipe so no item is skipped)
  - `start_x`, `start_y`, `end_x`, `end_y`, `duration_ms`, and `target_area`: exact coordinates and area
  - `explanation`: clearly describe where to swipe, how far, and what element to check for after each scroll.

Return STRICT JSON:
{{
  "requires_confirmation": <true if sensitive/destructive else false>,
  "steps": [
    {{
      "step_number": 1,
      "expected_screen": "<screen name>",
      "target_ui_element": "<text, content_desc, resource_id, or null>",
      "action_type": "<GESTURE>",
      "gesture_type": "<GESTURE>",
      "gesture_parameters": {{
        "direction": "<up|down|left|right|in|out|null>",
        "duration_ms": <int>,
        "start_x": <int>,
        "start_y": <int>,
        "end_x": <int or null>,
        "end_y": <int or null>,
        "target_area": "<area or null>",
        "tap_count": <int>,
        "pinch_scale": <float or null>,
        "scroll_strategy": "<top_to_bottom_scan|incremental|null>",
        "max_scroll_attempts": <int>,
        "step_fraction": <float or null>
      }},
      "expected_result": "<expected result>",
      "verification_condition": "<verification condition>",
      "label": "<short label>",
      "explanation": "<detailed instruction including swipe/scroll bounds and what to look for>"
    }}
  ]
}}"""


def _deterministic_workflow_plan(req: PlanWorkflowRequest) -> List[PlannedStepResponse]:
    ctx = req.device_context
    w, h = max(ctx.screen_width, 720), max(ctx.screen_height, 1280)
    cx, cy = w // 2, h // 2
    timing = EXECUTION_MODE_TIMING.get(req.execution_mode, EXECUTION_MODE_TIMING["slow"])
    goal_l = req.goal.lower()

    def mk(
        num: int,
        screen: str,
        target: Optional[str],
        action: str,
        expected: str,
        verify: str,
        x: int = cx,
        y: int = cy,
        end_x: Optional[int] = None,
        end_y: Optional[int] = None,
        direction: Optional[str] = None,
        area: Optional[str] = None,
        tap_count: int = 1,
        pinch_scale: Optional[float] = None,
        text_input: Optional[str] = None,
    ) -> PlannedStepResponse:
        dur = (
            timing["long_press_ms"] if action == "LONG_PRESS"
            else timing["pinch_ms"] if action in ("PINCH_IN", "PINCH_OUT")
            else timing["swipe_ms"] if action in ("SWIPE_UP", "SWIPE_DOWN", "SWIPE_LEFT", "SWIPE_RIGHT", "SCROLL")
            else timing["tap_ms"]
        )
        return _validate_and_clamp_step(
            PlannedStepResponse(
                step_number=num,
                expected_screen=screen,
                target_ui_element=target,
                action_type=action,
                gesture_type=action,
                gesture_parameters=GestureParameters(
                    direction=direction,
                    duration_ms=dur,
                    start_x=x,
                    start_y=y,
                    end_x=end_x,
                    end_y=end_y,
                    target_area=area,
                    tap_count=tap_count,
                    pinch_scale=pinch_scale,
                ),
                expected_result=expected,
                verification_condition=verify,
                x=x,
                y=y,
                end_x=end_x,
                end_y=end_y,
                text_input=text_input,
                duration_ms=dur,
                wait_after_ms=timing["wait_after_ms"],
                label=f"{action}: {target or expected}"[:48],
                explanation=expected,
                target_element=target,
                confidence=0.92,
                requires_confirmation=any(k in goal_l for k in SENSITIVE_GOAL_KEYWORDS),
                engine_used="local_hybrid_workflow_planner",
            ),
            ctx,
        )

    if "wallpaper" in goal_l or "वॉलपेपर" in goal_l:
        return [
            mk(1, "Any Screen", "Home", "HOME", "Return to Home Screen", "Home launcher icons are visible", 0, 0),
            mk(2, "Home Screen", None, "LONG_PRESS", "Open Home screen customization menu", "Wallpaper and style option appears", int(w * 0.2), int(h * 0.25), area="empty_home_area"),
            mk(3, "Home Customization", "Wallpaper and style", "TAP", "Open Wallpaper and style", "Change wallpapers button is visible", int(w * 0.25), int(h * 0.85)),
            mk(4, "Wallpaper and style", "Change wallpapers", "TAP", "Open wallpaper sources", "Gallery option is visible"),
            mk(5, "Wallpaper Sources", "Gallery", "TAP", "Open Gallery picker", "Photo grid is displayed"),
            mk(6, "Gallery", "Photo item", "TAP", "Select target wallpaper image", "Wallpaper preview screen is shown", int(w * 0.3), int(h * 0.4)),
            mk(7, "Wallpaper Preview", "Preview canvas", "SWIPE_LEFT", "Adjust image position on preview", "Preview framing updated", int(w * 0.7), cy, int(w * 0.35), cy, direction="left", area="wallpaper_preview"),
            mk(8, "Wallpaper Destination", "Home screen, Lock screen, or Both", "TAP", "Choose Home and Lock screens", "Done/Apply button is enabled", cx, int(h * 0.65)),
            mk(9, "Wallpaper Preview", "Done", "TAP", "Apply selected wallpaper", "Returns to Wallpaper and style or Home"),
            mk(10, "Home Screen", "Home", "VERIFY_SCREEN", "Verify new wallpaper applied", "Home Screen displays updated wallpaper without errors", 0, 0),
        ]

    if "developer" in goal_l:
        return [
            mk(1, "Any Screen", "Home", "HOME", "Return to Home Screen", "Home launcher visible", 0, 0),
            mk(2, "Home Screen", "Settings", "TAP", "Open Settings app", "Settings main list is displayed"),
            mk(3, "Settings", "Settings list", "SWIPE_UP", "Scroll down Settings menu", "About tablet is visible", cx, int(h * 0.78), cx, int(h * 0.22), direction="up", area="settings_list"),
            mk(4, "Settings", "About tablet", "TAP", "Open About tablet", "Software information item is visible"),
            mk(5, "About tablet", "Software information", "TAP", "Open Software information", "Build number item is visible"),
            mk(6, "Software information", "Build number", "TAP", "Tap Build number 7 times", "Developer mode enabled or PIN prompt shown", tap_count=7),
            mk(7, "Authentication / Transition", "PIN / Password", "WAIT", "Handle authentication prompt if displayed", "Developer mode toast or Settings screen ready", 0, 0),
            mk(8, "Software information", "Back", "BACK", "Navigate back to Settings", "Settings main list visible", 0, 0),
            mk(9, "Settings", "Settings list", "SCROLL", "Scroll to bottom of Settings", "Developer options item is visible", cx, int(h * 0.8), cx, int(h * 0.2), direction="down", area="settings_list"),
            mk(10, "Settings", "Developer options", "VERIFY_SCREEN", "Verify Developer options is present and active", "Developer options menu item is visible", 0, 0),
        ]

    if "multi window" in goal_l or "multi-window" in goal_l:
        return [
            mk(1, "Any Screen", "Home", "HOME", "Return to Home Screen", "Home launcher visible", 0, 0),
            mk(2, "Home Screen", "Settings", "TAP", "Open Settings app", "Settings main list is displayed"),
            mk(3, "Settings", "Settings list", "SWIPE_UP", "Scroll Settings to Advanced features", "Advanced features is visible", cx, int(h * 0.75), cx, int(h * 0.25), direction="up", area="settings_list"),
            mk(4, "Settings", "Advanced features", "TAP", "Open Advanced features", "Multi window option is visible"),
            mk(5, "Advanced features", "Multi window", "TAP", "Open Multi window settings", "Multi window switches are visible"),
            mk(6, "Multi window", "Multi window toggle", "TAP", "Turn on Multi window setting", "Toggle state changes to ON"),
            mk(7, "Multi window", "Multi window", "VERIFY_SCREEN", "Verify Multi window setting is enabled", "Multi window switch is ON without error dialog", 0, 0),
        ]

    return [
        mk(1, "Any Screen", "Home", "HOME", "Return to Home Screen", "Home launcher visible", 0, 0),
        mk(2, "Home Screen", "Settings", "TAP", f"Open Settings for '{req.goal}'", "Settings screen opened"),
        mk(3, "Settings", "Target Setting", "VERIFY_SCREEN", f"Verify screen state for '{req.goal}'", "Goal target reached", 0, 0),
    ]


async def plan_full_workflow(req: PlanWorkflowRequest) -> PlanWorkflowResponse:
    """Generates a complete structured Android UI action plan (GPT API primary when configured, hybrid fallback otherwise)."""
    t0 = time.perf_counter()
    mode = ModelMode(req.preferred_mode) if req.preferred_mode else config.model_mode
    prompt = _build_full_workflow_prompt(req)
    goal_l = req.goal.lower()
    requires_conf = any(k in goal_l for k in SENSITIVE_GOAL_KEYWORDS)

    parsed = {}
    eng = "local_hybrid_workflow_planner"
    try:
        if mode == ModelMode.ONLINE_OPENAI or (config.openai_api_key and req.preferred_mode is None and mode != ModelMode.LOCAL_VLM):
            if config.openai_api_key:
                parsed, eng = await _call_openai(prompt, screenshot_b64=None)
        elif mode == ModelMode.ONLINE_GEMINI and config.gemini_api_key:
            parsed, eng = await _call_gemini(prompt, screenshot_b64=None)
        elif mode == ModelMode.LOCAL_VLM:
            parsed, eng = await _call_ollama(prompt, screenshot_b64=None, use_vision=False)
    except Exception:
        parsed = {}

    steps: List[PlannedStepResponse] = []
    raw_steps = parsed.get("steps") if isinstance(parsed, dict) else None
    if isinstance(raw_steps, list) and raw_steps:
        for idx, item in enumerate(raw_steps[: req.max_steps], start=1):
            if isinstance(item, dict):
                step = _dict_to_step(item, eng, 0, step_index=idx, execution_mode=req.execution_mode, used_vision_fallback=False, goal=req.goal)
                steps.append(_validate_and_clamp_step(step, req.device_context))
        requires_conf = bool(parsed.get("requires_confirmation", requires_conf))
    else:
        steps = _deterministic_workflow_plan(req)[: req.max_steps]

    ctx = req.device_context
    return PlanWorkflowResponse(
        goal=req.goal,
        device=f"{ctx.manufacturer} {ctx.model} ({ctx.ui_skin})",
        execution_mode=req.execution_mode,
        requires_confirmation=requires_conf,
        steps=steps,
        engine_used=eng,
        latency_ms=int((time.perf_counter() - t0) * 1000),
    )
