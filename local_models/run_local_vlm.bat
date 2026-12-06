@echo off
setlocal
set "BASE_DIR=%~dp0"
set "HF_HOME=%BASE_DIR%hf_cache"
set "HUGGINGFACE_HUB_CACHE=%BASE_DIR%hf_cache"
set "TORCH_HOME=%BASE_DIR%hf_cache\torch"
set "TS_MODEL_DATA_DIR=%BASE_DIR%data"

echo Starting Task Scheduling v2 Local Model Setup in %BASE_DIR%
python "%BASE_DIR%setup_and_run.py" --download-weights
endlocal
