"""Dedicated local model runner & downloader for Task Scheduling v2.

Saves all HuggingFace model weights, caches, and generated data inside:
  <repo_root>/local_models/
    ├── hf_cache/   (downloaded model weights)
    └── data/       (runtime logs, screenshots, & analysis outputs)
"""

import os
import sys
from pathlib import Path

BASE_DIR = Path(__file__).resolve().parent
HF_CACHE_DIR = BASE_DIR / "hf_cache"
DATA_DIR = BASE_DIR / "data"

HF_CACHE_DIR.mkdir(parents=True, exist_ok=True)
DATA_DIR.mkdir(parents=True, exist_ok=True)

# Force all HuggingFace / Torch downloads into d:\Shiva\code\Task scheduling\local_models\hf_cache
os.environ["HF_HOME"] = str(HF_CACHE_DIR)
os.environ["HUGGINGFACE_HUB_CACHE"] = str(HF_CACHE_DIR)
os.environ["HF_HUB_DISABLE_SYMLINKS_WARNING"] = "1"
os.environ["HF_HUB_DISABLE_XET"] = "1"
os.environ["TORCH_HOME"] = str(HF_CACHE_DIR / "torch")
os.environ["TS_MODEL_DATA_DIR"] = str(DATA_DIR)

MODEL_ID = os.getenv("TS_LOCAL_HF_MODEL", "Qwen/Qwen2.5-VL-3B-Instruct")


def main() -> int:
    print(f"[Task Scheduling v2] Cache Dir : {HF_CACHE_DIR}")
    print(f"[Task Scheduling v2] Data Dir  : {DATA_DIR}")
    print(f"[Task Scheduling v2] Model ID  : {MODEL_ID}")

    try:
        import torch
        from transformers import AutoProcessor
    except ImportError as exc:
        print(f"Missing dependency: {exc}")
        print("Run: pip install torch transformers accelerate")
        return 1

    device = "cuda" if torch.cuda.is_available() else "cpu"
    print(f"[Task Scheduling v2] Compute   : {device}")
    if device == "cuda":
        print(f"[Task Scheduling v2] GPU       : {torch.cuda.get_device_name(0)}")

    print(f"[Task Scheduling v2] Downloading/verifying processor into {HF_CACHE_DIR}...")
    AutoProcessor.from_pretrained(MODEL_ID, cache_dir=str(HF_CACHE_DIR))
    print("[Task Scheduling v2] Processor ready!")

    if "--download-weights" in sys.argv:
        from transformers import AutoModelForImageTextToText
        print(f"[Task Scheduling v2] Downloading model weights for {MODEL_ID}...")
        AutoModelForImageTextToText.from_pretrained(
            MODEL_ID,
            cache_dir=str(HF_CACHE_DIR),
            torch_dtype=torch.float16 if device == "cuda" else torch.float32,
            device_map="auto" if device == "cuda" else None,
        )
        print("[Task Scheduling v2] Full model weights downloaded and ready!")

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
