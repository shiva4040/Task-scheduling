"""Task Scheduling v2 FastAPI Server.

Runs on the user's laptop (RTX 3050 6GB GPU) or a remote server.
Provides:
  - GET  /health
  - POST /v2/plan-step
  - POST /v2/verify-action
  - POST /v2/refresh-workflow
  - POST /v2/stt
  - POST /v2/config/mode
"""

import time
import httpx
from fastapi import FastAPI, File, Form, HTTPException, UploadFile
from fastapi.middleware.cors import CORSMiddleware
import uvicorn

from config import ModelMode, config
from models import (
    PlannedStepResponse,
    PlanStepRequest,
    RefreshWorkflowRequest,
    RefreshWorkflowResponse,
    SttResponse,
    VerifyActionRequest,
    VerifyActionResponse,
)
from ui_analyzer import plan_next_step, refresh_cached_workflow, verify_action_outcome

app = FastAPI(title="Task Scheduling v2 AI Server", version="2.0.0")

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_methods=["*"],
    allow_headers=["*"],
)


@app.get("/health")
async def health():
    return {
        "status": "ok",
        "version": "2.0.0",
        "model_mode": config.model_mode.value,
        "ollama_url": config.ollama_base_url,
        "ollama_vlm_model": config.ollama_vlm_model,
        "online_gemini_configured": bool(config.gemini_api_key),
        "online_openai_configured": bool(config.openai_api_key),
        "online_groq_stt_configured": bool(config.groq_api_key),
    }


@app.post("/v2/config/mode")
async def set_mode(mode: str = Form(...)):
    try:
        config.model_mode = ModelMode(mode)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=f"Invalid mode: {mode}") from exc
    return {"status": "ok", "model_mode": config.model_mode.value}


@app.post("/v2/plan-step", response_model=PlannedStepResponse)
async def api_plan_step(req: PlanStepRequest):
    return await plan_next_step(req)


@app.post("/v2/verify-action", response_model=VerifyActionResponse)
async def api_verify_action(req: VerifyActionRequest):
    return await verify_action_outcome(req)


@app.post("/v2/refresh-workflow", response_model=RefreshWorkflowResponse)
async def api_refresh_workflow(req: RefreshWorkflowRequest):
    return await refresh_cached_workflow(req)


@app.post("/v2/stt", response_model=SttResponse)
async def api_stt(
    audio: UploadFile = File(...),
    language: str = Form("en"),
):
    """Fast Speech-to-Text endpoint (uses Groq/OpenAI Whisper API if configured)."""
    t0 = time.perf_counter()
    audio_bytes = await audio.read()
    if not audio_bytes:
        raise HTTPException(status_code=400, detail="Empty audio payload")

    if config.groq_api_key:
        headers = {"Authorization": f"Bearer {config.groq_api_key}"}
        files = {"file": (audio.filename or "audio.wav", audio_bytes, audio.content_type or "audio/wav")}
        data = {"model": "whisper-large-v3-turbo", "language": language if language != "auto" else "en"}
        async with httpx.AsyncClient(timeout=15.0) as client:
            resp = await client.post("https://api.groq.com/openai/v1/audio/transcriptions", headers=headers, files=files, data=data)
            resp.raise_for_status()
            text = resp.json().get("text", "").strip()
            return SttResponse(
                text=text,
                language=language,
                engine_used="online_groq_whisper",
                latency_ms=int((time.perf_counter() - t0) * 1000),
            )

    if config.openai_api_key:
        headers = {"Authorization": f"Bearer {config.openai_api_key}"}
        files = {"file": (audio.filename or "audio.wav", audio_bytes, audio.content_type or "audio/wav")}
        data = {"model": "whisper-1", "language": language if language != "auto" else "en"}
        async with httpx.AsyncClient(timeout=15.0) as client:
            resp = await client.post("https://api.openai.com/v1/audio/transcriptions", headers=headers, files=files, data=data)
            resp.raise_for_status()
            text = resp.json().get("text", "").strip()
            return SttResponse(
                text=text,
                language=language,
                engine_used="online_openai_whisper",
                latency_ms=int((time.perf_counter() - t0) * 1000),
            )

    raise HTTPException(status_code=503, detail="No online STT API key configured on server; client should fall back to offline Whisper")


if __name__ == "__main__":
    uvicorn.run("main:app", host=config.host, port=config.port, reload=False)
