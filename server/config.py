"""Configuration for Task Scheduling v2 Laptop/Remote AI Server."""

import os
from enum import Enum
from pydantic import BaseModel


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

    # Online Vision & STT API keys (optional; used when online mode is active)
    gemini_api_key: str = os.getenv("GEMINI_API_KEY", "")
    gemini_model: str = os.getenv("GEMINI_MODEL", "gemini-2.5-flash")
    openai_api_key: str = os.getenv("OPENAI_API_KEY", "")
    openai_vision_model: str = os.getenv("OPENAI_VISION_MODEL", "gpt-4o-mini")
    groq_api_key: str = os.getenv("GROQ_API_KEY", "")
    online_stt_provider: str = os.getenv("TS_ONLINE_STT_PROVIDER", "groq")  # "groq" | "openai" | "gemini"


config = ServerConfig()
