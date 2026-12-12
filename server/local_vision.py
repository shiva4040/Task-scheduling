"""Combined OmniParser-v2.0 (YOLOv8 icon_detect) + 4-bit Qwen2.5-VL-3B local vision engine.

Runs 100% offline on RTX 3050 6GB VRAM (~2.7 GB peak VRAM) with zero external API keys.
"""

from __future__ import annotations

import base64
import io
import json
import os
import re
import threading
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

_REPO_ROOT = Path(__file__).resolve().parent.parent
_OMNI_YOLO_PATH = _REPO_ROOT / "local_models" / "omniparser_v2" / "icon_detect" / "model.pt"
_HF_CACHE_DIR = _REPO_ROOT / "local_models" / "hf_cache"
_QWEN_MODEL_ID = os.getenv("TS_LOCAL_HF_MODEL", "Qwen/Qwen2.5-VL-3B-Instruct")
_LORA_ADAPTER_PATH = _REPO_ROOT / "local_models" / "lora_adapters" / "qwen25vl_3b_100k_part20"

_LOCK = threading.Lock()
_YOLO_MODEL: Any = None
_QWEN_PROCESSOR: Any = None
_QWEN_MODEL: Any = None
_LOAD_FAILED: bool = False


def is_available() -> bool:
    if os.getenv("TS_DISABLE_LOCAL_VISION", "0") == "1":
        return False
    if not _OMNI_YOLO_PATH.exists() or not _HF_CACHE_DIR.exists():
        return False
    try:
        import torch  # type: ignore
        return bool(torch.cuda.is_available())
    except Exception:
        return False


def _ensure_loaded() -> bool:
    global _YOLO_MODEL, _QWEN_PROCESSOR, _QWEN_MODEL, _LOAD_FAILED
    if _LOAD_FAILED:
        return False
    if _YOLO_MODEL is not None and _QWEN_MODEL is not None and _QWEN_PROCESSOR is not None:
        return True

    with _LOCK:
        if _LOAD_FAILED:
            return False
        if _YOLO_MODEL is not None and _QWEN_MODEL is not None and _QWEN_PROCESSOR is not None:
            return True
        try:
            os.environ["HF_HUB_OFFLINE"] = "1"
            os.environ["TRANSFORMERS_OFFLINE"] = "1"
            import torch  # type: ignore
            from ultralytics import YOLO  # type: ignore
            from transformers import (  # type: ignore
                AutoModelForImageTextToText,
                AutoProcessor,
                BitsAndBytesConfig,
            )

            _YOLO_MODEL = YOLO(str(_OMNI_YOLO_PATH))
            bnb = BitsAndBytesConfig(
                load_in_4bit=True,
                bnb_4bit_quant_type="nf4",
                bnb_4bit_compute_dtype=torch.float16,
                bnb_4bit_use_double_quant=True,
            )
            _QWEN_PROCESSOR = AutoProcessor.from_pretrained(
                _QWEN_MODEL_ID,
                cache_dir=str(_HF_CACHE_DIR),
                local_files_only=True,
            )
            _QWEN_MODEL = AutoModelForImageTextToText.from_pretrained(
                _QWEN_MODEL_ID,
                cache_dir=str(_HF_CACHE_DIR),
                local_files_only=True,
                quantization_config=bnb,
                device_map="auto",
                use_kernels=False,
            )
            if _LORA_ADAPTER_PATH.exists():
                try:
                    from peft import PeftModel  # type: ignore
                    _QWEN_MODEL = PeftModel.from_pretrained(_QWEN_MODEL, str(_LORA_ADAPTER_PATH))
                    print(f"[local_vision] Loaded LoRA adapter: {_LORA_ADAPTER_PATH}", flush=True)
                except Exception as lora_exc:
                    print(f"[local_vision] LoRA load skipped: {lora_exc}", flush=True)
            return True
        except Exception:
            _LOAD_FAILED = True
            return False


def _extract_json(raw: str) -> dict:
    raw = raw.strip()
    try:
        obj = json.loads(raw)
        if isinstance(obj, dict):
            return obj
        if isinstance(obj, list) and obj:
            return {"steps": obj}
    except Exception:
        pass
    m = re.search(r"\{.*\}", raw, re.DOTALL)
    if m:
        try:
            obj = json.loads(m.group(0))
            if isinstance(obj, dict):
                return obj
        except Exception:
            pass
    m_arr = re.search(r"\[.*\]", raw, re.DOTALL)
    if m_arr:
        try:
            arr = json.loads(m_arr.group(0))
            if isinstance(arr, list) and arr:
                return {"steps": arr}
        except Exception:
            pass
    act_m = re.search(r'"action_type"\s*:\s*"([^"]+)"', raw)
    if act_m:
        recovered: Dict[str, Any] = {"action_type": act_m.group(1)}
        for k in ("gesture_type", "target_ui_element", "target_element", "text_input", "label", "expected_screen"):
            km = re.search(rf'"{k}"\s*:\s*"([^"]*)"', raw)
            if km:
                recovered[k] = km.group(1)
        for k in ("x", "y", "duration_ms"):
            nm = re.search(rf'"{k}"\s*:\s*(-?\d+)', raw)
            if nm:
                recovered[k] = int(nm.group(1))
        return recovered
    if '"steps"' in raw or '"gesture"' in raw:
        step_objs = []
        for sm in re.finditer(r"\{[^{}]*\}", raw):
            try:
                so = json.loads(sm.group(0))
                if isinstance(so, dict) and ("gesture" in so or "description" in so or "step" in so):
                    step_objs.append(so)
            except Exception:
                pass
        if step_objs:
            return {"steps": step_objs}
    return {}


def analyze_sync(
    prompt: str,
    screenshot_b64: Optional[str],
    use_omniparser: bool = True,
) -> Tuple[dict, str]:
    """Runs OmniParser icon_detect (when needed) + 4-bit Qwen2.5-VL-3B synchronously on CUDA."""
    if not _ensure_loaded():
        raise RuntimeError("Local OmniParser+Qwen2.5-VL engine unavailable")

    import torch  # type: ignore
    from PIL import Image  # type: ignore

    images: List[Image.Image] = []
    omni_summary = ""
    if screenshot_b64:
        raw_bytes = base64.b64decode(screenshot_b64)
        img = Image.open(io.BytesIO(raw_bytes)).convert("RGB")
        w, h = img.size
        if use_omniparser:
            yolo_res = _YOLO_MODEL.predict(img, device=0, conf=0.02, iou=0.45, imgsz=1024, verbose=False)
            boxes = (
                yolo_res[0].boxes.xyxy.cpu().tolist()
                if yolo_res and yolo_res[0].boxes is not None
                else []
            )
            if boxes:
                lines = [
                    f"box[{i}] bbox={[int(v) for v in b]} center=({int((b[0]+b[2])/2)},{int((b[1]+b[3])/2)})"
                    for i, b in enumerate(boxes[:30])
                ]
                omni_summary = (
                    f"\nOmniParser detected {len(boxes)} UI elements on {w}x{h} screen:\n"
                    + "\n".join(lines)
                    + "\n"
                )
        scale = min(1.0, 896.0 / max(w, h))
        if scale < 1.0:
            img = img.resize((int(w * scale), int(h * scale)))
        images.append(img)

    content: List[Dict[str, Any]] = []
    if images:
        content.append({"type": "image", "image": images[0]})
    content.append({"type": "text", "text": f"{prompt}{omni_summary}"})

    messages = [{"role": "user", "content": content}]
    text_prompt = _QWEN_PROCESSOR.apply_chat_template(
        messages, tokenize=False, add_generation_prompt=True
    )
    inputs = _QWEN_PROCESSOR(
        text=[text_prompt],
        images=images if images else None,
        padding=True,
        return_tensors="pt",
    ).to("cuda")

    with torch.no_grad():
        out_ids = _QWEN_MODEL.generate(**inputs, max_new_tokens=380, do_sample=False)
    trimmed = out_ids[:, inputs.input_ids.shape[1] :]
    decoded = _QWEN_PROCESSOR.batch_decode(trimmed, skip_special_tokens=True)[0]
    parsed = _extract_json(decoded)
    if not parsed:
        print(f"[local_vision] JSON parse empty! raw={decoded[:300]!r}", flush=True)
    return parsed, "local_omniparser_qwen2.5vl_3b"
