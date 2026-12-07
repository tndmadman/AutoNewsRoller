#!/usr/bin/env python3
"""Cache Qwen model snapshots; fall back to a regular directory on Windows privilege errors."""
import json
import os
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
LOCAL = ROOT / 'output' / 'runtime' / 'qwen_models'
MODEL_IDS = tuple('Qwen/Qwen3-TTS-12Hz-1.7B-' + mode for mode in ('CustomVoice', 'VoiceDesign', 'Base'))

def model_dir(model_id):
    return LOCAL / model_id.replace('/', '--')

def model_source(model_id):
    # Only use completed local downloads, and only for the known supported IDs.
    if model_id not in MODEL_IDS:
        return model_id
    directory = model_dir(model_id)
    try:
        metadata = json.loads((directory / '.anr-ready.json').read_text(encoding='utf-8'))
        if metadata.get('model_id') == model_id and (directory / 'config.json').is_file() and (directory / 'model.safetensors').is_file():
            return str(directory)
    except (OSError, ValueError):
        pass
    return model_id

def download_model(model_id, snapshot_download):
    source = model_source(model_id)
    if source != model_id:
        print('Already downloaded:', source, flush=True)
        return source
    try:
        return snapshot_download(repo_id=model_id, max_workers=1)
    except OSError as exc:
        if getattr(exc, 'winerror', None) != 1314:
            raise
        print('Windows denied symlink creation; using a normal local model directory:', model_id, flush=True)
        directory = model_dir(model_id)
        directory.mkdir(parents=True, exist_ok=True)
        # local_dir uses ordinary files, not cache symlinks.
        snapshot_download(repo_id=model_id, local_dir=str(directory), max_workers=1)
        if not (directory / 'config.json').is_file() or not (directory / 'model.safetensors').is_file():
            raise RuntimeError('Local model download incomplete: ' + model_id)
        temp = directory / '.anr-ready.tmp'
        temp.write_text(json.dumps({'model_id': model_id}), encoding='utf-8')
        os.replace(temp, directory / '.anr-ready.json')
        return str(directory)

def main():
    from huggingface_hub import snapshot_download
    for model_id in MODEL_IDS:
        print('Checking', model_id, flush=True)
        print('Ready:', download_model(model_id, snapshot_download), flush=True)

if __name__ == '__main__':
    main()
