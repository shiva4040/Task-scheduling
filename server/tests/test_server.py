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
                "history": [{"step_number": 1, "action_type": "HOME", "label": "Go to Home"}],
                "ui_nodes": [],
            },
            headers=AUTH_HEADERS,
        )
        assert plan.status_code == 200
        data = plan.json()
        assert data["action_type"] == "SWIPE"
        assert 0 <= data["x"] < dev["screen_width"]
        assert 0 <= data["y"] < dev["screen_height"]
        assert 0 <= data["end_y"] < dev["screen_height"]
