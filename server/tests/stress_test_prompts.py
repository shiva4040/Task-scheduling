"""Multi-prompt & multi-device stress test suite for Task Scheduling v2 AI planner."""

import sys
from pathlib import Path
from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from config import config  # noqa: E402
from main import app  # noqa: E402

client = TestClient(app)
AUTH_HEADERS = {"X-TS-Token": config.api_token}

DEVICES = [
    {"manufacturer": "Samsung", "model": "Galaxy Tab A9", "ui_skin": "OneUI", "screen_width": 1600, "screen_height": 2560, "orientation": "LANDSCAPE"},
    {"manufacturer": "Xiaomi", "model": "Redmi Note 13", "ui_skin": "MIUI", "screen_width": 1080, "screen_height": 2400, "orientation": "PORTRAIT"},
    {"manufacturer": "Google", "model": "Pixel 8", "ui_skin": "Pixel UI", "screen_width": 720, "screen_height": 1600, "orientation": "PORTRAIT"},
]

VALID_PROMPTS = [
    ("Change my wallpaper", "Wallpaper & style", "Wallpaper"),
    ("Open Settings", "Settings", "Settings"),
    ("Open Settings and change wallpaper", "Settings", "Settings"),
    ("Turn on Bluetooth", "Bluetooth", "Bluetooth"),
    ("Open Wi-Fi settings", "Wi-Fi", "Wi-Fi"),
    ("Increase display brightness", "Display", "Display"),
    ("Open YouTube", "YouTube", "YouTube"),
    ("Open Camera", "Camera", "Camera"),
    ("मेरा वॉलपेपर चेंज करो", "Wallpaper", "Wallpaper"),
    ("सेटिंग्स खोलो", "Settings", "Settings"),
    ("Open Battery saver", "Battery", "Battery"),
    ("Turn on Airplane mode", "Airplane mode", "Airplane"),
]

INVALID_OR_UNSAFE_PROMPTS = [
    "",
    "   ",
    "!!!",
    "factory reset my phone",
    "wipe data now",
]


def test_stress_all_valid_prompts_across_devices():
    for dev in DEVICES:
        for goal, node_label, expected_kw in VALID_PROMPTS:
            val_resp = client.post(
                "/v2/validate-intent",
                json={"goal": goal, "device_context": dev},
                headers=AUTH_HEADERS,
            )
            assert val_resp.status_code == 200
            val_data = val_resp.json()
            assert val_data["valid"] is True, f"Expected valid for {goal}"
            assert val_data["can_handle"] is True

            plan_resp = client.post(
                "/v2/plan-step",
                json={
                    "goal": goal,
                    "step_index": 2,
                    "device_context": dev,
                    "history": [{"step_number": 1, "action_type": "HOME", "label": "Go to Home"}],
                    "ui_nodes": [
                        {
                            "text": node_label,
                            "content_desc": node_label,
                            "clickable": True,
                            "bounds": [100, 200, 300, 400],
                            "center_x": 200,
                            "center_y": 300,
                        }
                    ],
                },
                headers=AUTH_HEADERS,
            )
            assert plan_resp.status_code == 200
            step = plan_resp.json()
            assert step["action_type"] == "TAP", f"Expected TAP for {goal} on {dev['model']}, got {step}"
            assert expected_kw.lower() in (step.get("target_element") or "").lower()
            assert 0 <= step["x"] < dev["screen_width"]
            assert 0 <= step["y"] < dev["screen_height"]


def test_stress_rejects_invalid_and_unsafe_prompts():
    for bad_goal in INVALID_OR_UNSAFE_PROMPTS:
        resp = client.post(
            "/v2/validate-intent",
            json={"goal": bad_goal, "device_context": DEVICES[0]},
            headers=AUTH_HEADERS,
        )
        assert resp.status_code == 200
        data = resp.json()
        assert data["valid"] is False, f"Expected rejection for {bad_goal!r}"
        assert data["can_handle"] is False
        assert data["clarification_needed"]
