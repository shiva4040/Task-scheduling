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
    PlannedStepResponse,
    PlanStepRequest,
    RefreshWorkflowRequest,
    RefreshWorkflowResponse,
    UiNode,
    ValidateIntentRequest,
    ValidateIntentResponse,
    VerifyActionRequest,
    VerifyActionResponse,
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

Previous Steps:
{history_text}

Current Screen UI Elements:
{_format_nodes_for_prompt(req.ui_nodes)}

Decide ONLY the single NEXT coordinate-based action to move closer to the goal.
Rules for coordinate-based gestures:
- Use "TAP" with (x, y) inside 0..{ctx.screen_width} x 0..{ctx.screen_height} to click an element.
- Use "SWIPE" with (x, y) -> (end_x, end_y) to scroll lists, swipe up on Home for App Drawer, or open Quick Settings.
- Use "TEXT_INPUT" with text_input when typing into a focused search/input field.
- Use "BACK" or "HOME" for system navigation, and "DONE" with is_done=true when the goal is complete.

Return STRICT JSON with keys:
{{
  "action_type": "TAP" | "SWIPE" | "HOME" | "BACK" | "TEXT_INPUT" | "WAIT" | "DONE",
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


def _heuristic_match_node(goal: str, nodes: List[UiNode], history_count: int, ctx: DeviceContext) -> Optional[PlannedStepResponse]:
    """Ultra-fast deterministic matcher over Accessibility UI nodes (<5ms) for common navigation & instant offline fallback."""
    goal_l = goal.lower()

    # Build prioritized keyword list: specific targets first, then general goal words, then 'settings' navigation
    target_keywords: List[str] = []
    if "wallpaper" in goal_l or "वॉलपेपर" in goal_l:
        target_keywords.extend(["wallpaper", "wallpapers", "wallpaper & style", "personalization", "themes", "display"])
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
                return PlannedStepResponse(
                    action_type="TAP",
                    x=node.center_x,
                    y=node.center_y,
                    label=f"Tap {label[:30]}",
                    explanation=f"Matched UI element '{label}' for goal '{goal}'",
                    target_element=label,
                    confidence=0.88,
                    is_done=False,
                    engine_used="local_hybrid_node_matcher",
                )

    # If step 1 and target app/settings isn't visible yet, go HOME first
    if history_count == 0:
        return PlannedStepResponse(
            action_type="HOME",
            x=0,
            y=0,
            label="Go to Home Screen",
            explanation="Start from Home screen to locate target app or Settings",
            confidence=0.85,
            is_done=False,
            engine_used="local_hybrid_node_matcher",
        )

    # Otherwise scroll down to reveal more options
    cx = ctx.screen_width // 2
    return PlannedStepResponse(
        action_type="SWIPE",
        x=cx,
        y=int(ctx.screen_height * 0.72),
        end_x=cx,
        end_y=int(ctx.screen_height * 0.28),
        duration_ms=350,
        label="Scroll Down",
        explanation="Target element not visible yet; scrolling down to reveal more items",
        confidence=0.70,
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


def _dict_to_step(parsed: dict, engine_used: str, latency_ms: int) -> PlannedStepResponse:
    action = str(parsed.get("action_type", "WAIT")).upper()
    is_done = bool(parsed.get("is_done", False)) or action == "DONE"
    return PlannedStepResponse(
        action_type=action,
        x=int(parsed.get("x") or 0),
        y=int(parsed.get("y") or 0),
        end_x=int(parsed["end_x"]) if parsed.get("end_x") is not None else None,
        end_y=int(parsed["end_y"]) if parsed.get("end_y") is not None else None,
        text_input=parsed.get("text_input"),
        label=str(parsed.get("label") or action),
        explanation=str(parsed.get("explanation") or ""),
        target_element=parsed.get("target_element"),
        confidence=float(parsed.get("confidence") or 0.85),
        is_done=is_done,
        is_error=False,
        engine_used=engine_used,
        latency_ms=latency_ms,
    )


def _validate_and_clamp_step(step: PlannedStepResponse, ctx: DeviceContext) -> PlannedStepResponse:
    """Self-check: clamps coordinates to the device's physical screen bounds."""
    max_w = max(ctx.screen_width, 1)
    max_h = max(ctx.screen_height, 1)
    if step.action_type in ("TAP", "LONG_PRESS", "DOUBLE_TAP"):
        step.x = max(0, min(step.x, max_w - 1))
        step.y = max(0, min(step.y, max_h - 1))
    elif step.action_type in ("SWIPE", "DRAG"):
        step.x = max(0, min(step.x, max_w - 1))
        step.y = max(0, min(step.y, max_h - 1))
        if step.end_x is not None:
            step.end_x = max(0, min(step.end_x, max_w - 1))
        if step.end_y is not None:
            step.end_y = max(0, min(step.end_y, max_h - 1))
    return step


async def plan_next_step(req: PlanStepRequest) -> PlannedStepResponse:
    t0 = time.perf_counter()
    mode = ModelMode(req.preferred_mode) if req.preferred_mode else config.model_mode
    prompt = _build_planner_prompt(req)

    try:
        if mode == ModelMode.ONLINE_GEMINI:
            parsed, eng = await _call_gemini(prompt, req.screenshot_base64)
            if parsed.get("action_type"):
                return _validate_and_clamp_step(_dict_to_step(parsed, eng, int((time.perf_counter() - t0) * 1000)), req.device_context)

        elif mode == ModelMode.ONLINE_OPENAI:
            parsed, eng = await _call_openai(prompt, req.screenshot_base64)
            if parsed.get("action_type"):
                return _validate_and_clamp_step(_dict_to_step(parsed, eng, int((time.perf_counter() - t0) * 1000)), req.device_context)

        elif mode == ModelMode.LOCAL_VLM:
            parsed, eng = await _call_ollama(prompt, req.screenshot_base64, use_vision=True)
            if parsed.get("action_type"):
                return _validate_and_clamp_step(_dict_to_step(parsed, eng, int((time.perf_counter() - t0) * 1000)), req.device_context)

        else:  # LOCAL_HYBRID
            # Try local Ollama text/vision if running; otherwise instant node matcher
            try:
                use_vis = bool(req.screenshot_base64) and not req.ui_nodes
                parsed, eng = await _call_ollama(prompt, req.screenshot_base64, use_vision=use_vis)
                if parsed.get("action_type"):
                    return _validate_and_clamp_step(_dict_to_step(parsed, eng, int((time.perf_counter() - t0) * 1000)), req.device_context)
            except Exception:
                pass
    except Exception:
        # Graceful fallback to fast local UI-node matcher
        pass

    fallback = _heuristic_match_node(req.goal, req.ui_nodes, len(req.history), req.device_context)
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
