"""Configuration for Task Scheduling v2 Laptop/Remote AI Server."""

import os
import secrets
from enum import Enum
from pathlib import Path
from pydantic import BaseModel


def _load_dotenv() -> None:
    env_file = Path(__file__).resolve().parent / ".env"
    if not env_file.exists():
        return
    for line in env_file.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        os.environ.setdefault(k.strip(), v.strip())


_load_dotenv()


def _load_or_create_token() -> str:
    env_tok = os.getenv("TS_API_TOKEN", "").strip()
    if env_tok:
        return env_tok
    token_file = Path(__file__).resolve().parent / ".server_token"
    if token_file.exists():
        saved = token_file.read_text(encoding="utf-8").strip()
        if saved:
            return saved
    generated = secrets.token_urlsafe(24)
    token_file.write_text(generated, encoding="utf-8")
    return generated


class ModelMode(str, Enum):
    LOCAL_HYBRID = "local_hybrid"      # Accessibility UI Tree + Fast Local LLM/Heuristics (or Ollama)
    LOCAL_VLM = "local_vlm"            # Local Vision-Language Model (Ollama qwen2.5vl:3b / HF Qwen2.5-VL-3B)
    ONLINE_GEMINI = "online_gemini"    # Google Gemini Vision API (Online)
    ONLINE_OPENAI = "online_openai"    # OpenAI Vision API (Online)


class ServerConfig(BaseModel):
    host: str = os.getenv("TS_SERVER_HOST", "0.0.0.0")
    port: int = int(os.getenv("TS_SERVER_PORT", "8000"))
    model_mode: ModelMode = ModelMode(os.getenv("TS_MODEL_MODE", ModelMode.LOCAL_HYBRID.value))

    # Local Ollama / VLM settings (optimized for RTX 3050 6GB VRAM)
    ollama_base_url: str = os.getenv("OLLAMA_BASE_URL", "http://127.0.0.1:11434")
    ollama_vlm_model: str = os.getenv("OLLAMA_VLM_MODEL", "qwen2.5vl:3b")
    ollama_text_model: str = os.getenv("OLLAMA_TEXT_MODEL", "qwen2.5:3b")
    ollama_num_ctx: int = int(os.getenv("OLLAMA_NUM_CTX", "16384"))
    ollama_num_predict: int = int(os.getenv("OLLAMA_NUM_PREDICT", "2048"))

    # Online Vision & STT API keys (optional; used when online mode is active)
    gemini_api_key: str = os.getenv("GEMINI_API_KEY", "")
    gemini_model: str = os.getenv("GEMINI_MODEL", "gemini-3.5-flash-lite")
    openai_api_key: str = os.getenv("OPENAI_API_KEY", "")
    openai_vision_model: str = os.getenv("OPENAI_VISION_MODEL", "gpt-4o-mini")
    groq_api_key: str = os.getenv("GROQ_API_KEY", "")
    online_stt_provider: str = os.getenv("TS_ONLINE_STT_PROVIDER", "groq")  # "groq" | "openai" | "gemini"
    api_token: str = _load_or_create_token()


config = ServerConfig()
