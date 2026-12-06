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


class PlannedStepResponse(BaseModel):
    action_type: str  # TAP, SWIPE, HOME, BACK, TEXT_INPUT, WAIT, DONE
    x: int = 0
    y: int = 0
    end_x: Optional[int] = None
    end_y: Optional[int] = None
    text_input: Optional[str] = None
    duration_ms: int = 150
    wait_after_ms: int = 600
    label: str = ""
    explanation: str = ""
    target_element: Optional[str] = None
    confidence: float = 0.9
    is_done: bool = False
    is_error: bool = False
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


class ValidateIntentResponse(BaseModel):
    valid: bool
    can_handle: bool
    understood_intent: str
    clarification_needed: Optional[str] = None
    suggested_steps_preview: List[str] = Field(default_factory=list)
    latency_ms: int = 0
