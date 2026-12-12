"""Pydantic schemas for Task Scheduling v2 Client-Server API."""

from typing import List, Optional
from pydantic import BaseModel, Field


class DeviceContext(BaseModel):
    manufacturer: str = "Unknown"
    model: str = "Unknown"
    ui_skin: str = "Stock Android"  # e.g., OneUI, MIUI, HyperOS, ColorOS, OxygenOS, Pixel
    android_version: str = "14"
    api_level: int = 34
    screen_width: int = 1080
    screen_height: int = 2400
    density: float = 2.75
    orientation: str = "PORTRAIT"


class UiNode(BaseModel):
    text: str = ""
    content_desc: str = ""
    resource_id: str = ""
    class_name: str = ""
    clickable: bool = False
    scrollable: bool = False
    bounds: List[int] = Field(default_factory=lambda: [0, 0, 0, 0])  # [left, top, right, bottom]
    center_x: int = 0
    center_y: int = 0


class StepHistoryItem(BaseModel):
    step_number: int
    action_type: str
    label: str = ""
    x: int = 0
    y: int = 0
    target_element: Optional[str] = None


class PlanStepRequest(BaseModel):
    goal: str
    screenshot_base64: Optional[str] = None
    ui_nodes: List[UiNode] = Field(default_factory=list)
    device_context: DeviceContext = Field(default_factory=DeviceContext)
    history: List[StepHistoryItem] = Field(default_factory=list)
    step_index: int = 1
    max_steps: int = 12
    preferred_mode: Optional[str] = None
    execution_mode: str = "slow"  # slow | normal | fast
    vision_fallback_only: bool = True
    planned_steps: List[str] = Field(default_factory=list)


class GestureParameters(BaseModel):
    direction: Optional[str] = None  # up, down, left, right, in, out
    duration_ms: int = 300
    start_x: int = 0
    start_y: int = 0
    end_x: Optional[int] = None
    end_y: Optional[int] = None
    target_area: Optional[str] = None
    tap_count: int = 1
    pinch_scale: Optional[float] = None
    scroll_strategy: Optional[str] = None  # "top_to_bottom_scan" | "incremental"
    max_scroll_attempts: int = 1
    step_fraction: Optional[float] = None  # e.g., 0.45 of screen height per scroll


class PlannedStepResponse(BaseModel):
    step_number: int = 1
    expected_screen: str = ""
    target_ui_element: Optional[str] = None
    action_type: str  # TAP, DOUBLE_TAP, LONG_PRESS, SWIPE_UP, SWIPE_DOWN, SWIPE_LEFT, SWIPE_RIGHT, SCROLL, PINCH_IN, PINCH_OUT, BACK, WAIT, VERIFY_SCREEN, HOME, TEXT_INPUT, DONE
    gesture_type: str = "TAP"
    gesture_parameters: GestureParameters = Field(default_factory=GestureParameters)
    expected_result: str = ""
    verification_condition: str = ""
    x: int = 0
    y: int = 0
    end_x: Optional[int] = None
    end_y: Optional[int] = None
    text_input: Optional[str] = None
    duration_ms: int = 300
    wait_after_ms: int = 1200
    label: str = ""
    explanation: str = ""
    target_element: Optional[str] = None
    confidence: float = 0.9
    is_done: bool = False
    is_error: bool = False
    used_vision_fallback: bool = False
    requires_confirmation: bool = False
    engine_used: str = "local_hybrid"
    latency_ms: int = 0


class PlanWorkflowRequest(BaseModel):
    goal: str
    device_context: DeviceContext = Field(default_factory=DeviceContext)
    execution_mode: str = "slow"  # slow | normal | fast
    preferred_mode: Optional[str] = None
    max_steps: int = 15


class PlanWorkflowResponse(BaseModel):
    goal: str
    device: str
    execution_mode: str = "slow"
    requires_confirmation: bool = False
    is_conversational: bool = False
    chat_reply: Optional[str] = None
    steps: List[PlannedStepResponse] = Field(default_factory=list)
    engine_used: str = "local_hybrid"
    latency_ms: int = 0


class VerifyActionRequest(BaseModel):
    goal: str
    executed_steps: List[StepHistoryItem] = Field(default_factory=list)
    screenshot_base64: Optional[str] = None
    ui_nodes: List[UiNode] = Field(default_factory=list)
    device_context: DeviceContext = Field(default_factory=DeviceContext)
    preferred_mode: Optional[str] = None


class VerifyActionResponse(BaseModel):
    verified: bool
    confidence: float = 0.9
    reason: str = ""
    should_revise: bool = False
    suggested_recovery_action: Optional[PlannedStepResponse] = None
    engine_used: str = "local_hybrid"
    latency_ms: int = 0


class RefreshWorkflowRequest(BaseModel):
    workflow_id: str
    goal: str
    steps: List[StepHistoryItem] = Field(default_factory=list)
    device_context: DeviceContext = Field(default_factory=DeviceContext)
    latest_screenshot_base64: Optional[str] = None
    ui_nodes: List[UiNode] = Field(default_factory=list)


class RefreshWorkflowResponse(BaseModel):
    workflow_id: str
    needs_update: bool = False
    updated_steps: List[PlannedStepResponse] = Field(default_factory=list)
    reason: str = "Workflow verified up to date"
    latency_ms: int = 0


class SttResponse(BaseModel):
    text: str
    language: str = "en"
    engine_used: str = "online"
    latency_ms: int = 0


class ValidateIntentRequest(BaseModel):
    goal: str
    device_context: DeviceContext = Field(default_factory=DeviceContext)
    preferred_mode: str = "local_hybrid"


class ValidateIntentResponse(BaseModel):
    valid: bool
    can_handle: bool
    understood_intent: str
    clarification_needed: Optional[str] = None
    suggested_steps_preview: List[str] = Field(default_factory=list)
    latency_ms: int = 0
