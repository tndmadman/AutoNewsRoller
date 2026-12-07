# Narration selection

Run setup_voice_generators_windows.bat on the GPU worker. It installs the existing
isolated Kokoro and Qwen environments, checks CUDA and caches three Qwen models.
Requires Python 3.11, network access, NVIDIA CUDA-compatible driver and sufficient
disk space. Restart controller, worker and any old Qwen service before testing.
The installer does not change safety settings or deploy software.

The Command Center Narration panel saves engine and voice on the controller.
Choices apply to new claims (including retries); active claims retain their
selection. Auto preserves the existing Kokoro pool with Qwen fallback. Explicit
choices fail visibly rather than silently substitute a different voice. Updated
workers advertise narration_selection_v1 so older workers cannot ignore a
selected voice. All video modes use the shared narration path.

INVISIBLE SUN is an original cinematic synthetic voice. VoiceDesign generates
a short reference on first use and stores it in output/runtime/voice_profiles.
The Qwen Base model conditions future narration on that generated reference.
No film recording or actor reference is included. Back up this local reference
to preserve identity across workers; do not overwrite it while jobs are active.
Switching Qwen models releases the previous model under the resident server lock.
Audio still goes through existing measured duration, rendering and audit paths.

## Validation
Run build_windows.bat, the existing Java and browser tests, then create one
non-publishing canary per generator and production mode. Verify engine/voice in
metadata, WAV validity, captions, duration, A/V sync and restart persistence.
Switch the generator during an active claim and verify the next claim uses the
new selection. Confirm an old worker cannot claim an explicit voice job.
No GPU performance or voice-match guarantee is made.

### Windows symlink restrictions
If Hugging Face reports WinError 1314, the installer automatically retries the affected model in `output/runtime/qwen_models` using regular files. The server uses that completed local snapshot. Existing successful downloads remain in the Hugging Face cache. The affected model may need additional disk space or another download. Do not delete the existing cache just to fix this error. SoX on PATH may be needed for some audio processing; Flash Attention is optional for the configured SDPA backend.
