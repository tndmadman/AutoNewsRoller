@echo off
setlocal
cd /d "%~dp0"
echo Installing isolated AutoNewsRoller voice environments.
echo Existing controller settings and safety environments are not modified.
py -3.11 --version >nul 2>&1
if errorlevel 1 (
  echo Python 3.11 with the Windows py launcher is required.
  goto fail
)
if not exist ".venv-kokoro\Scripts\python.exe" py -3.11 -m venv .venv-kokoro || goto fail
if not exist ".venv-qwen3-tts\Scripts\python.exe" py -3.11 -m venv .venv-qwen3-tts || goto fail
".venv-kokoro\Scripts\python.exe" -m pip install -r requirements-kokoro.txt || goto fail
".venv-kokoro\Scripts\python.exe" -c "import kokoro,soundfile,numpy; print('Kokoro imports OK')" || goto fail
".venv-qwen3-tts\Scripts\python.exe" -m pip install torch torchaudio --index-url https://download.pytorch.org/whl/cu124 || goto fail
".venv-qwen3-tts\Scripts\python.exe" -m pip install -r requirements-qwen3-tts.txt qwen-tts || goto fail
".venv-qwen3-tts\Scripts\python.exe" -c "import torch,qwen_tts; assert torch.cuda.is_available(), 'CUDA unavailable'; print(torch.cuda.get_device_name(0))" || goto fail
echo Downloading Qwen models to the local Hugging Face cache...
".venv-qwen3-tts\Scripts\python.exe" tools\download_qwen_models.py || goto fail
where sox >nul 2>&1
if errorlevel 1 echo NOTE: SoX executable not found on PATH. Install SoX if audio processing requires it.
echo Setup complete. Restart the controller, workers and any old Qwen helper.
echo Choose the narration generator and voice in the Command Center.
pause
exit /b 0
:fail
echo Voice setup failed. Review the error above. No successful GPU render is implied.
pause
exit /b 1
