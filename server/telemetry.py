"""Real-time telemetry store for Task Scheduling v2 Admin Monitor."""

from collections import deque
from dataclasses import asdict, dataclass, field
from datetime import datetime
from threading import Lock
from typing import Any, Deque, Dict, List, Optional


@dataclass
class AdminEvent:
    timestamp: str
    event_type: str  # register_device | plan_step | verify_action | refresh_workflow | stt
    goal: str = ""
    step_index: int = 0
    action_type: str = ""
    x: int = 0
    y: int = 0
    end_x: Optional[int] = None
    end_y: Optional[int] = None
    label: str = ""
    explanation: str = ""
    engine_used: str = ""
    latency_ms: int = 0
    confidence: float = 0.0
    ui_nodes_count: int = 0
    verified: Optional[bool] = None


class AdminTelemetryStore:
    def __init__(self, max_events: int = 100):
        self._lock = Lock()
        self._events: Deque[AdminEvent] = deque(maxlen=max_events)
        self._latest_screenshot_b64: Optional[str] = None
        self._latest_device: Optional[Dict[str, Any]] = None
        self._latest_ui_nodes: List[Dict[str, Any]] = []

    def record_device(self, device: Dict[str, Any]) -> None:
        with self._lock:
            self._latest_device = device
            self._events.appendleft(
                AdminEvent(
                    timestamp=datetime.now().strftime("%H:%M:%S"),
                    event_type="register_device",
                    label=f"{device.get('manufacturer', '')} {device.get('model', '')} ({device.get('ui_skin', '')})",
                    explanation=f"{device.get('screen_width')}x{device.get('screen_height')} Android {device.get('android_version')}",
                )
            )

    def record_plan_step(
        self,
        goal: str,
        step_index: int,
        action_type: str,
        x: int,
        y: int,
        end_x: Optional[int],
        end_y: Optional[int],
        label: str,
        explanation: str,
        engine_used: str,
        latency_ms: int,
        confidence: float,
        screenshot_b64: Optional[str],
        ui_nodes: List[Dict[str, Any]],
    ) -> None:
        with self._lock:
            if screenshot_b64:
                self._latest_screenshot_b64 = screenshot_b64
            if ui_nodes:
                self._latest_ui_nodes = ui_nodes[:50]
            self._events.appendleft(
                AdminEvent(
                    timestamp=datetime.now().strftime("%H:%M:%S"),
                    event_type="plan_step",
                    goal=goal,
                    step_index=step_index,
                    action_type=action_type,
                    x=x,
                    y=y,
                    end_x=end_x,
                    end_y=end_y,
                    label=label,
                    explanation=explanation,
                    engine_used=engine_used,
                    latency_ms=latency_ms,
                    confidence=confidence,
                    ui_nodes_count=len(ui_nodes),
                )
            )

    def record_verify(
        self,
        goal: str,
        verified: bool,
        reason: str,
        engine_used: str,
        latency_ms: int,
        screenshot_b64: Optional[str],
    ) -> None:
        with self._lock:
            if screenshot_b64:
                self._latest_screenshot_b64 = screenshot_b64
            self._events.appendleft(
                AdminEvent(
                    timestamp=datetime.now().strftime("%H:%M:%S"),
                    event_type="verify_action",
                    goal=goal,
                    action_type="VERIFY",
                    label="Verified" if verified else "Needs Revision",
                    explanation=reason,
                    engine_used=engine_used,
                    latency_ms=latency_ms,
                    verified=verified,
                )
            )

    def snapshot(self, model_mode: str) -> Dict[str, Any]:
        with self._lock:
            return {
                "model_mode": model_mode,
                "device_profile": self._latest_device,
                "latest_screenshot_base64": self._latest_screenshot_b64,
                "latest_ui_nodes_count": len(self._latest_ui_nodes),
                "events": [asdict(e) for e in self._events],
            }


telemetry = AdminTelemetryStore()
