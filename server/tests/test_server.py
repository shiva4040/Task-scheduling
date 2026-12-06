"""Unit tests for Task Scheduling v2 FastAPI server."""

import sys
from pathlib import Path
from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from config import config  # noqa: E402
from main import app  # noqa: E402

client = TestClient(app)
AUTH_HEADERS = {"X-TS-Token": config.api_token}


def test_health():
    resp = client.get("/health")
    assert resp.status_code == 200
    data = resp.json()
    assert data["status"] == "ok"
    assert data["version"] == "2.0.0"


def test_plan_step_matches_settings_node():
    payload = {
        "goal": "Change my wallpaper",
        "step_index": 1,
        "device_context": {
            "manufacturer": "Samsung",
            "model": "Galaxy S24",
            "ui_skin": "OneUI",
            "android_version": "14",
            "api_level": 34,
            "screen_width": 1080,
            "screen_height": 2340,
        },
        "ui_nodes": [
            {
                "text": "Settings",
                "content_desc": "Settings",
                "clickable": True,
                "bounds": [100, 400, 300, 600],
                "center_x": 200,
                "center_y": 500,
            }
        ],
    }
    resp = client.post("/v2/plan-step", json=payload, headers=AUTH_HEADERS)
    assert resp.status_code == 200
    data = resp.json()
    assert data["action_type"] == "TAP"
    assert data["x"] == 200
    assert data["y"] == 500
    assert data["is_done"] is False


def test_verify_action_detects_error_screen():
    payload = {
        "goal": "Change my wallpaper",
        "executed_steps": [
            {"step_number": 1, "action_type": "TAP", "label": "Tap Settings", "x": 200, "y": 500}
        ],
        "ui_nodes": [
            {"text": "Unfortunately, Settings has stopped", "clickable": False, "center_x": 540, "center_y": 1000}
        ],
    }
    resp = client.post("/v2/verify-action", json=payload, headers=AUTH_HEADERS)
    assert resp.status_code == 200
    data = resp.json()
    assert data["verified"] is False
    assert data["should_revise"] is True


def test_refresh_workflow_updates_shifted_coordinates():
    payload = {
        "workflow_id": "wf-1",
        "goal": "Change my wallpaper",
        "steps": [
            {
                "step_number": 1,
                "action_type": "TAP",
                "label": "Tap Wallpaper",
                "x": 200,
                "y": 500,
                "target_element": "Wallpaper",
            }
        ],
        "ui_nodes": [
            {
                "text": "Wallpaper & style",
                "clickable": True,
                "center_x": 220,
                "center_y": 560,
            }
        ],
    }
    resp = client.post("/v2/refresh-workflow", json=payload, headers=AUTH_HEADERS)
    assert resp.status_code == 200
    data = resp.json()
    assert data["needs_update"] is True
    assert data["updated_steps"][0]["x"] == 220
    assert data["updated_steps"][0]["y"] == 560


def test_unauthorized_request_rejected():
    resp = client.post("/v2/plan-step", json={"goal": "Change my wallpaper"})
    assert resp.status_code == 401

    resp_bad = client.post("/v2/plan-step", json={"goal": "Change my wallpaper"}, headers={"X-TS-Token": "wrong-token"})
    assert resp_bad.status_code == 401


def test_register_device_and_multi_device_bounds():
    devices = [
        {"manufacturer": "Samsung", "model": "Galaxy Tab A9", "ui_skin": "OneUI", "screen_width": 1600, "screen_height": 2560, "orientation": "LANDSCAPE"},
        {"manufacturer": "Xiaomi", "model": "Redmi Note 13", "ui_skin": "MIUI", "screen_width": 1080, "screen_height": 2400, "orientation": "PORTRAIT"},
        {"manufacturer": "Google", "model": "Pixel 8", "ui_skin": "Pixel UI", "screen_width": 720, "screen_height": 1600, "orientation": "PORTRAIT"},
    ]
    for dev in devices:
        reg = client.post("/v2/register-device", json=dev, headers=AUTH_HEADERS)
        assert reg.status_code == 200
        assert reg.json()["status"] == "registered"

        # Step 2 (history non-empty) without visible target -> contextual SWIPE within screen bounds
        plan = client.post(
            "/v2/plan-step",
            json={
                "goal": "Open Bluetooth and turn it on",
                "step_index": 2,
                "device_context": dev,
                "preferred_mode": "local_hybrid",
                "history": [{"step_number": 1, "action_type": "HOME", "label": "Go to Home"}],
                "ui_nodes": [],
            },
            headers=AUTH_HEADERS,
        )
        assert plan.status_code == 200
        data = plan.json()
        assert data["action_type"] in ("SWIPE", "SWIPE_UP")
        assert 0 <= data["x"] < dev["screen_width"]
        assert 0 <= data["y"] < dev["screen_height"]
        assert 0 <= data["end_y"] < dev["screen_height"]


def test_plan_workflow_three_scenarios_structured_json():
    tab_a9 = {
        "manufacturer": "Samsung",
        "model": "Galaxy Tab A9",
        "ui_skin": "OneUI",
        "android_version": "14",
        "api_level": 34,
        "screen_width": 800,
        "screen_height": 1340,
        "orientation": "PORTRAIT",
    }
    scenarios = [
        ("Change My Wallpaper", {"LONG_PRESS", "TAP", "SWIPE_LEFT", "VERIFY_SCREEN"}),
        ("Enable Developer Options", {"HOME", "TAP", "SWIPE_UP", "SCROLL", "BACK", "WAIT", "VERIFY_SCREEN"}),
        ("Turn on Multi Window setting", {"HOME", "TAP", "SWIPE_UP", "VERIFY_SCREEN"}),
    ]
    for goal, expected_gestures in scenarios:
        resp = client.post(
            "/v2/plan-workflow",
            json={"goal": goal, "device_context": tab_a9, "execution_mode": "slow", "preferred_mode": "local_hybrid"},
            headers=AUTH_HEADERS,
        )
        assert resp.status_code == 200
        data = resp.json()
        assert data["execution_mode"] == "slow"
        steps = data["steps"]
        assert len(steps) >= 5
        actions_seen = set()
        for idx, step in enumerate(steps, start=1):
            assert step["step_number"] == idx
            assert "expected_screen" in step and step["expected_screen"]
            assert "target_ui_element" in step
            assert step["action_type"]
            assert step["gesture_type"] == step["action_type"]
            assert "gesture_parameters" in step
            assert step["expected_result"]
            assert step["verification_condition"]
            assert step["wait_after_ms"] >= 1500
            actions_seen.add(step["action_type"])
        assert expected_gestures.issubset(actions_seen), f"Missing gestures for {goal}: {expected_gestures - actions_seen}"


def test_gpt_api_accessibility_first_and_vision_fallback(monkeypatch):
    import ui_analyzer

    calls = []

    async def fake_openai(prompt: str, screenshot_b64):
        calls.append({"prompt": prompt, "has_screenshot": screenshot_b64 is not None})
        if screenshot_b64 is None:
            return (
                {
                    "step_number": 2,
                    "expected_screen": "Settings",
                    "target_ui_element": "About tablet",
                    "action_type": "TAP",
                    "gesture_type": "TAP",
                    "gesture_parameters": {"duration_ms": 180, "start_x": 240, "start_y": 900, "tap_count": 1},
                    "expected_result": "Open About tablet",
                    "verification_condition": "Software information visible",
                    "x": 240,
                    "y": 900,
                    "confidence": 0.94,
                    "is_done": False,
                },
                "online_openai:gpt-4o-mini",
            )
        return (
            {
                "step_number": 3,
                "expected_screen": "Wallpaper Preview",
                "target_ui_element": None,
                "action_type": "PINCH_IN",
                "gesture_type": "PINCH_IN",
                "gesture_parameters": {"direction": "in", "duration_ms": 750, "start_x": 400, "start_y": 600, "pinch_scale": 0.7},
                "expected_result": "Zoom out wallpaper preview",
                "verification_condition": "Wallpaper edges fit screen",
                "x": 400,
                "y": 600,
                "confidence": 0.88,
                "is_done": False,
            },
            "online_openai:gpt-4o-mini",
        )

    monkeypatch.setattr(ui_analyzer, "_call_openai", fake_openai)

    # 1. Accessibility resolves element -> screenshot MUST NOT be sent to GPT Vision
    r1 = client.post(
        "/v2/plan-step",
        json={
            "goal": "Enable Developer Options",
            "step_index": 2,
            "preferred_mode": "online_openai",
            "execution_mode": "slow",
            "vision_fallback_only": True,
            "screenshot_base64": "ZmFrZV9zY3JlZW5zaG90",
            "ui_nodes": [{"text": "About tablet", "clickable": True, "center_x": 240, "center_y": 900}],
        },
        headers=AUTH_HEADERS,
    )
    assert r1.status_code == 200
    d1 = r1.json()
    assert d1["used_vision_fallback"] is False
    assert calls[-1]["has_screenshot"] is False
    assert d1["target_ui_element"] == "About tablet"

    # 2. Accessibility empty -> screenshot IS sent to GPT Vision fallback
    r2 = client.post(
        "/v2/plan-step",
        json={
            "goal": "Change My Wallpaper",
            "step_index": 3,
            "preferred_mode": "online_openai",
            "execution_mode": "slow",
            "vision_fallback_only": True,
            "screenshot_base64": "ZmFrZV9zY3JlZW5zaG90",
            "ui_nodes": [],
        },
        headers=AUTH_HEADERS,
    )
    assert r2.status_code == 200
    d2 = r2.json()
    assert d2["used_vision_fallback"] is True
    assert d2["action_type"] == "PINCH_IN"
    assert d2["gesture_type"] == "PINCH_IN"
    assert d2["duration_ms"] >= 750
    assert calls[-1]["has_screenshot"] is True


def test_execution_modes_timing_and_all_gestures():
    gestures = [
        "TAP", "DOUBLE_TAP", "LONG_PRESS",
        "SWIPE_UP", "SWIPE_DOWN", "SWIPE_LEFT", "SWIPE_RIGHT",
        "SCROLL", "PINCH_IN", "PINCH_OUT", "BACK", "WAIT", "VERIFY_SCREEN",
    ]
    import ui_analyzer
    from models import DeviceContext

    ctx = DeviceContext(manufacturer="Samsung", model="Galaxy Tab A9", ui_skin="OneUI", screen_width=800, screen_height=1340)
    for g in gestures:
        step = ui_analyzer._dict_to_step({"action_type": g, "gesture_type": g, "x": 400, "y": 600}, "test", 1, execution_mode="slow")
        clamped = ui_analyzer._validate_and_clamp_step(step, ctx)
        assert clamped.action_type == g
        assert clamped.gesture_type == g
        assert clamped.wait_after_ms >= 1500
