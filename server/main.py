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

import hashlib
import hmac
import json
import secrets
import socket
import threading
import time
import httpx
from contextlib import asynccontextmanager
from fastapi import Depends, FastAPI, File, Form, Header, HTTPException, UploadFile
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import HTMLResponse
from pathlib import Path
import uvicorn

from config import ModelMode, config
from models import (
    DeviceContext,
    PlannedStepResponse,
    PlanStepRequest,
    PlanWorkflowRequest,
    PlanWorkflowResponse,
    RefreshWorkflowRequest,
    RefreshWorkflowResponse,
    SttResponse,
    ValidateIntentRequest,
    ValidateIntentResponse,
    VerifyActionRequest,
    VerifyActionResponse,
)
from vision_engine import plan_full_workflow, plan_next_step, refresh_cached_workflow, validate_user_intent, verify_action_outcome
from telemetry import telemetry

_discovery_stop = threading.Event()


def _server_fingerprint() -> str:
    return hashlib.sha256(config.api_token.encode("utf-8")).hexdigest()[:12]


def _verify_token(x_ts_token: str = Header(default="")) -> None:
    if not x_ts_token or not hmac.compare_digest(x_ts_token, config.api_token):
        raise HTTPException(status_code=401, detail="Invalid or missing X-TS-Token")


def _udp_discovery_loop(http_port: int, discovery_port: int = 8001):
    """Responds to Android LAN UDP broadcast discovery packets with a server fingerprint."""
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        sock.bind(("0.0.0.0", discovery_port))
        sock.settimeout(1.0)
        while not _discovery_stop.is_set():
            try:
                data, addr = sock.recvfrom(1024)
                if b"TASK_SCHEDULING_V2_DISCOVER" in data:
                    reply = json.dumps({
                        "service": "task_scheduling_v2",
                        "port": http_port,
                        "version": "2.0.0",
                        "server_id": _server_fingerprint(),
                        "token": config.api_token,
                        "model_mode": config.model_mode.value,
                    }).encode("utf-8")
                    sock.sendto(reply, addr)
            except socket.timeout:
                continue
            except OSError:
                break
    except OSError:
        pass
    finally:
        sock.close()


@asynccontextmanager
async def lifespan(_app: FastAPI):
    _discovery_stop.clear()
    print(f"\n[Task Scheduling v2] Pairing Token (X-TS-Token): {config.api_token}")
    print(f"[Task Scheduling v2] Server Fingerprint: {_server_fingerprint()}\n")
    t = threading.Thread(target=_udp_discovery_loop, args=(config.port,), daemon=True)
    t.start()
    yield
    _discovery_stop.set()


app = FastAPI(title="Task Scheduling v2 AI Server", version="2.0.0", lifespan=lifespan)

app.add_middleware(
    CORSMiddleware,
    allow_origins=[
        "http://localhost",
        "http://127.0.0.1",
        "https://task-scheduling4040.vercel.app",
    ],
    allow_methods=["GET", "POST", "OPTIONS"],
    allow_headers=["Content-Type", "X-TS-Token"],
)


@app.middleware("http")
async def add_private_network_header(request, call_next):
    response = await call_next(request)
    response.headers["Access-Control-Allow-Private-Network"] = "true"
    return response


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


_pending_otp: dict = {"code": "", "expires_at": 0.0, "email": ""}
ADMIN_ALLOWED_EMAIL = "shiva19503@gmail.com"


@app.post("/v2/admin/request-otp")
async def admin_request_otp(email: str = Form(...)):
    clean_email = email.strip().lower()
    if clean_email != ADMIN_ALLOWED_EMAIL:
        raise HTTPException(status_code=403, detail="Unauthorized Gmail address")
    code = f"{secrets.randbelow(900000) + 100000}"
    _pending_otp["code"] = code
    _pending_otp["email"] = clean_email
    _pending_otp["expires_at"] = time.time() + 300.0
    print(f"\n[Task Scheduling v2 Admin] OTP for {clean_email}: {code} (valid 5 min)\n")
    return {"status": "otp_generated", "expires_in_sec": 300}


@app.post("/v2/admin/verify-otp")
async def admin_verify_otp(email: str = Form(...), otp: str = Form(...)):
    clean_email = email.strip().lower()
    if clean_email != ADMIN_ALLOWED_EMAIL:
        raise HTTPException(status_code=403, detail="Unauthorized Gmail address")
    if not _pending_otp["code"] or time.time() > _pending_otp["expires_at"]:
        raise HTTPException(status_code=401, detail="OTP expired or not requested")
    if not hmac.compare_digest(otp.strip(), _pending_otp["code"]):
        raise HTTPException(status_code=401, detail="Invalid OTP")
    _pending_otp["code"] = ""
    return {"verified": True, "email": clean_email}


@app.get("/admin", response_class=HTMLResponse)
async def admin_dashboard():
    admin_html = Path(__file__).resolve().parent.parent / "admin" / "index.html"
    if not admin_html.exists():
        raise HTTPException(status_code=404, detail="Admin UI not found")
    return HTMLResponse(admin_html.read_text(encoding="utf-8"))


@app.get("/v2/admin/state")
async def admin_state():
    return telemetry.snapshot(config.model_mode.value)


@app.post("/v2/register-device", dependencies=[Depends(_verify_token)])
async def register_device(ctx: DeviceContext):
    """Stores the connected Android device's hardware/OS/UI-skin context for contextual planning."""
    profile_path = Path(__file__).resolve().parent / ".device_profile.json"
    profile_path.write_text(ctx.model_dump_json(indent=2), encoding="utf-8")
    telemetry.record_device(ctx.model_dump())
    return {
        "status": "registered",
        "device": f"{ctx.manufacturer} {ctx.model}",
        "ui_skin": ctx.ui_skin,
        "android_version": ctx.android_version,
    }


@app.post("/v2/config/mode", dependencies=[Depends(_verify_token)])
async def set_mode(mode: str = Form(...)):
    try:
        config.model_mode = ModelMode(mode)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=f"Invalid mode: {mode}") from exc
    return {"status": "ok", "model_mode": config.model_mode.value}


@app.post("/v2/validate-intent", response_model=ValidateIntentResponse, dependencies=[Depends(_verify_token)])
async def api_validate_intent(req: ValidateIntentRequest):
    return await validate_user_intent(req)


@app.post("/v2/plan-workflow", response_model=PlanWorkflowResponse, dependencies=[Depends(_verify_token)])
async def api_plan_workflow(req: PlanWorkflowRequest):
    return await plan_full_workflow(req)


@app.post("/v2/plan-step", response_model=PlannedStepResponse, dependencies=[Depends(_verify_token)])
async def api_plan_step(req: PlanStepRequest):
    step = await plan_next_step(req)
    telemetry.record_plan_step(
        goal=req.goal,
        step_index=req.step_index,
        action_type=step.action_type,
        x=step.x,
        y=step.y,
        end_x=step.end_x,
        end_y=step.end_y,
        label=step.label,
        explanation=step.explanation,
        engine_used=step.engine_used,
        latency_ms=step.latency_ms,
        confidence=step.confidence,
        screenshot_b64=req.screenshot_base64,
        ui_nodes=[n.model_dump() for n in req.ui_nodes],
    )
    return step


@app.post("/v2/verify-action", response_model=VerifyActionResponse, dependencies=[Depends(_verify_token)])
async def api_verify_action(req: VerifyActionRequest):
    res = await verify_action_outcome(req)
    telemetry.record_verify(
        goal=req.goal,
        verified=res.verified,
        reason=res.reason,
        engine_used=res.engine_used,
        latency_ms=res.latency_ms,
        screenshot_b64=req.screenshot_base64,
    )
    return res


@app.post("/v2/refresh-workflow", response_model=RefreshWorkflowResponse, dependencies=[Depends(_verify_token)])
async def api_refresh_workflow(req: RefreshWorkflowRequest):
    return await refresh_cached_workflow(req)


@app.post("/v2/stt", response_model=SttResponse, dependencies=[Depends(_verify_token)])
async def api_stt(
    audio: UploadFile = File(...),
    language: str = Form("en"),
):
    """Speech-to-Text endpoint: tries local faster-whisper, Groq/OpenAI Whisper, then Gemini Audio STT before client Whisper fallback."""
    import base64
    import tempfile

    t0 = time.perf_counter()
    audio_bytes = await audio.read()
    if not audio_bytes:
        raise HTTPException(status_code=400, detail="Empty audio payload")

    # 1. Try local faster-whisper if installed on laptop
    try:
        from faster_whisper import WhisperModel  # type: ignore

        with tempfile.NamedTemporaryFile(suffix=".wav", delete=True) as tmp:
            tmp.write(audio_bytes)
            tmp.flush()
            model = WhisperModel("base", device="auto", compute_type="int8")
            segments, _ = model.transcribe(tmp.name, language=None if language == "auto" else language)
            text = " ".join(seg.text.strip() for seg in segments).strip()
            if text:
                return SttResponse(
                    text=text,
                    language=language,
                    engine_used="local_faster_whisper",
                    latency_ms=int((time.perf_counter() - t0) * 1000),
                )
    except ImportError:
        pass
    except Exception:
        pass

    # 2. Try Groq / OpenAI Whisper if configured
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

    # 3. Try Gemini Audio STT (supports live Hindi/Hinglish/English transcription & translation)
    if config.gemini_api_key:
        audio_b64 = base64.b64encode(audio_bytes).decode("ascii")
        mime_type = audio.content_type or "audio/wav"
        prompt = (
            "Transcribe this spoken audio accurately. If it is in Hindi or Hinglish, "
            "transcribe it clearly (preserving English app/command words). Return ONLY the transcribed text."
        )
        url = f"https://generativelanguage.googleapis.com/v1beta/models/{config.gemini_model}:generateContent?key={config.gemini_api_key}"
        payload = {
            "contents": [{
                "parts": [
                    {"text": prompt},
                    {"inline_data": {"mime_type": mime_type, "data": audio_b64}},
                ]
            }],
            "generationConfig": {"temperature": 0.0, "maxOutputTokens": 512},
        }
        try:
            async with httpx.AsyncClient(timeout=15.0) as client:
                resp = await client.post(url, json=payload)
                resp.raise_for_status()
                data = resp.json()
                text = data["candidates"][0]["content"]["parts"][0]["text"].strip()
                if text:
                    return SttResponse(
                        text=text,
                        language=language,
                        engine_used=f"online_gemini_stt:{config.gemini_model}",
                        latency_ms=int((time.perf_counter() - t0) * 1000),
                    )
        except Exception:
            pass

    raise HTTPException(status_code=503, detail="No STT engine available on server; client should fall back to offline Whisper")


from pydantic import BaseModel


class TtsRequest(BaseModel):
    text: str
    voice: str = "en-US-AvaMultilingualNeural"
    rate: str = "-12%"


_TTS_VOICE_ALIASES = {
    "warm_male": "en-US-AndrewMultilingualNeural",
    "warm_female": "en-US-AvaMultilingualNeural",
    "hi_male": "hi-IN-MadhurNeural",
    "hi_female": "hi-IN-SwaraNeural",
}
_TTS_CACHE: dict[tuple[str, str, str], bytes] = {}


@app.post("/v2/tts", dependencies=[Depends(_verify_token)])
async def api_tts(req: TtsRequest):
    """Synthesizes warm, natural neural speech (MP3) via edge-tts."""
    from fastapi.responses import Response
    import edge_tts

    text = (req.text or "").strip()
    if not text:
        raise HTTPException(status_code=400, detail="Empty text")

    voice = _TTS_VOICE_ALIASES.get(req.voice, req.voice) or "en-US-AndrewMultilingualNeural"
    rate = req.rate or "+0%"
    cache_key = (text, voice, rate)
    if cache_key in _TTS_CACHE:
        return Response(content=_TTS_CACHE[cache_key], media_type="audio/mpeg")

    try:
        comm = edge_tts.Communicate(text=text, voice=voice, rate=rate)
        chunks: list[bytes] = []
        async for chunk in comm.stream():
            if chunk.get("type") == "audio" and chunk.get("data"):
                chunks.append(chunk["data"])
        audio_bytes = b"".join(chunks)
        if not audio_bytes:
            raise RuntimeError("Empty audio stream from edge-tts")
        if len(_TTS_CACHE) >= 64:
            _TTS_CACHE.pop(next(iter(_TTS_CACHE)))
        _TTS_CACHE[cache_key] = audio_bytes
        return Response(content=audio_bytes, media_type="audio/mpeg")
    except Exception as exc:
        raise HTTPException(status_code=503, detail=f"TTS synthesis failed: {exc}")


if __name__ == "__main__":
    uvicorn.run("main:app", host=config.host, port=config.port, reload=False)
