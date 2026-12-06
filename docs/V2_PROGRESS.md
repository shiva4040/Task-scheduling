# Task Scheduling Version 2.0 — Implementation Progress

## Part 1: Completed & Verified ✅
1. **Python FastAPI v2 Laptop Server (`server/`)**
   - `server/config.py`: Configurable modes (`local_hybrid`, `local_vlm`, `online_gemini`, `online_openai`), RTX 3050 6GB Ollama defaults (`qwen2.5vl:3b` / `qwen2.5:3b`), and online STT (`groq` / `openai`).
   - `server/models.py`: Pydantic contracts for `DeviceContext`, `UiNode`, `PlanStepRequest`/`PlannedStepResponse`, `VerifyActionRequest`/`VerifyActionResponse`, `RefreshWorkflowRequest`/`RefreshWorkflowResponse`, `SttResponse`.
   - `server/ui_analyzer.py`: Pluggable UI analysis + fast Accessibility UI-node matcher + Ollama/Gemini/OpenAI adapters + end-of-action verification + 24h refresh coordinate updater.
   - `server/main.py`: FastAPI endpoints (`/health`, `/v2/plan-step`, `/v2/verify-action`, `/v2/refresh-workflow`, `/v2/stt`, `/v2/config/mode`).
   - `server/tests/test_server.py`: 4/4 tests passing (`pytest`).

2. **Android v2 Core Foundation (`app/`)**
   - `AndroidManifest.xml` & `accessibility_service_config.xml`: Added `INTERNET`, `usesCleartextTraffic="true"`, and `android:canTakeScreenshot="true"`.
   - `BotPreferences.kt`: Added v2 server URL, hybrid STT toggle, AI agent toggle, and model mode.
   - `v2/DeviceContextProvider.kt`: Collects manufacturer, model, UI skin (OneUI/MIUI/HyperOS/ColorOS/OxygenOS/Pixel), OS version, API level, and screen resolution.
   - `v2/V2ServerClient.kt`: HTTP/JSON client for `/health`, `/v2/plan-step`, `/v2/verify-action`, and `/v2/stt`.
   - `voice/HybridSpeechRecognitionEngine.kt`: Online STT with automatic offline Whisper fallback when internet is off or fails.
   - `accessibility/TaskSchedulingAccessibilityService.kt`: Added `takeScreenshotBase64()` (API 30+) and `captureUiNodes()`.
   - `V2FoundationTest.kt`: Unit tests for UI skin detection, JSON contracts, and hybrid STT offline fallback.

---

## Part 2: Remaining Work (Next Session) 🔜
1. **`V2AutomationOrchestrator.kt`**:
   - Cache-first replay: Check `WorkflowPersistenceRepository` for recorded workflow matching user goal → run immediately if found (even offline).
   - First-time AI discovery loop: Capture screenshot + UI nodes + device context → call `/v2/plan-step` → execute step → repeat until `isDone` → save recorded steps locally.
   - End-of-action verification: Capture final screenshot after action completes → call `/v2/verify-action` → auto-revise & save if wrong screen/error.
2. **24-Hour Silent Background Refresh (`WorkflowRefreshScheduler.kt`)**:
   - Schedule every 24h; check `PowerManager.isInteractive == false` (screen off) so user is never disturbed; verify/update cached steps via `/v2/refresh-workflow`.
3. **V2 Settings & Connection UI**:
   - UI in Settings/Assistant to configure laptop server IP (`v2ServerUrl`), test `/health`, switch `local_hybrid` / `local_vlm` / `online_gemini` / `online_openai`, and toggle Hybrid STT.
4. **Final Integration Tests & APK Build** (`./gradlew assembleDebug`).
