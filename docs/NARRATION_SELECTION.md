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

## Audio-only voice testing
On the GPU worker, open its local web console (default http://127.0.0.1:8788), then choose **08 / VOICE TEST**. Pause the worker and let the current claim finish, or drain it. Choose any explicit engine and voice, type up to 1000 characters, and select Generate Audio Sample. Listen or download the WAV. It runs the same narrator implementations as video jobs, with no controller claim, video render, upload, or saved voice-setting change. Only one test runs at a time; the latest audio is retained in memory until replaced or the console restarts. Resume/start/restart is blocked during preview synthesis. The generated INVISIBLE SUN speaker reference persists normally. Tests on a separate headless worker are not coordinated by the local console; stop other GPU-intensive programs if needed.

## Imported reference voices
In the local GPU worker's Voice Test tab, use Import Reference Voice. Upload WAV or MP3 (3–30 seconds, max 4 MiB), enter a name, attest authorization, and choose x-vector-only or provide an exact transcript. FFmpeg normalizes the recording to 24 kHz mono. Save creates an immutable local ID, then selects it for the audio-only preview. Profiles are stored in output/runtime/voice_profiles/imported; the worker heartbeat advertises IDs only. Refresh controller narration settings and select Qwen3 Voice Clone / the saved ID after a worker heartbeat. A job is eligible only on a connected worker advertising the profile. Restart the old Qwen helper before using the new mode. No imported voice is bundled or transmitted to GitHub or the controller. Back up the local profile directories if needed. For public news use, obtain voice-use permission and disclose synthetic narration. Avoid music and multiple speakers in the reference.

## Voice effects
The same duration-preserving Python processor is used for the local Voice Test and all production narration modes. Select Masked speaker at 75% for the approved saturation/filtering/21 ms and 49 ms doubling/modulation preset (Cinematic antagonist is an alias). Preview defaults to Masked speaker / 75%; production keeps existing settings unchanged until the operator saves the effect in the controller. Other presets are radio, digital, and deep (dark tonal effect, not a pitch shifter). None and zero intensity bypass processing. Existing sample rates and frame counts are preserved; effect selection is included in narration cache fingerprints and recorded in narration metadata. Requires NumPy, SciPy and soundfile in the existing Qwen Python environment. Run `python tools/test_voice_effects.py` in that environment for synthetic DSP tests. Update both controller and worker; old workers cannot claim jobs with enabled effects. Audio processing is independent of images, scanners and publication checks.

### Controller voice profile synchronization
The controller shows Qwen3 Voice Clone even when no profiles are available, and updates the available profile catalog every five seconds while the page is visible (without replacing unsaved choices while editing). The status line distinguishes offline workers, old workers without profile support, and connected workers reporting zero profiles. Import requests an immediate heartbeat if the worker is running. Use SYNC TO CONTROLLER in the worker Voice Test tab to request another authenticated heartbeat, including when the worker is paused. The controller still requires a connected worker reporting the exact selected profile before saving a clone and assigning jobs. Local recordings remain local. Update both controller and worker, and ensure the worker console and controller point to the same installation/endpoint.

## Narration writing theme
The main controller's Narration panel offers Default News (existing wording, default) and Dystopian Investigative Commentary (calm, restrained, evidence-led, dark investigative style). Save Narration Settings persists the theme with the existing voice/effect choices. New video claims receive the setting; active jobs keep their claim snapshot. Standard and framing script generation and repairs receive the style instruction; meme continuation and repair retain their satire contract with a deadpan style. Locked openings, factual boundaries, validation, attribution and safety requirements are unchanged. Dry-run fixtures remain deterministic and are not examples of the live style. Non-default themes invalidate the script checkpoint and are recorded in video provenance. Older workers cannot claim non-default themes. Update both controller and worker.
