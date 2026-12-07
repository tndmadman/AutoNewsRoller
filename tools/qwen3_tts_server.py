#!/usr/bin/env python3
"""Persistent lazy Qwen3-TTS 1.7B CustomVoice server with explicit GPU release and owned shutdown."""
import gc, io, json, os, re, threading, traceback, wave
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

HOST=os.environ.get('AUTONEWS_QWEN3_HOST','127.0.0.1'); PORT=int(os.environ.get('AUTONEWS_QWEN3_PORT','8765'))
MODEL_ID=os.environ.get('AUTONEWS_QWEN3_MODEL','Qwen/Qwen3-TTS-12Hz-1.7B-CustomVoice')
OWNER_TOKEN=os.environ.get('AUTONEWS_QWEN3_OWNER_TOKEN',''); OWNER_FILE=os.environ.get('AUTONEWS_QWEN3_OWNER_FILE','')
MODEL=None; TORCH=None; LOCK=threading.RLock(); SERVER=None; LOADED_ID=None
DESIGN_ID='Qwen/Qwen3-TTS-12Hz-1.7B-VoiceDesign'
BASE_ID='Qwen/Qwen3-TTS-12Hz-1.7B-Base'
PROFILE_DIR=Path(__file__).resolve().parents[1]/'output/runtime/voice_profiles'
PROFILE_TEXT='The facts tell a different story. We examine the evidence, explain the context, and report what is known.'
PROFILE_INSTRUCT='An original masculine baritone narrator, natural human resonance, measured pacing, restrained and analytical delivery, slightly gravelly, clear articulation, dark cinematic broadcast tone, no shouting, no imitation of a specific person.'


def write_owner():
    if not OWNER_TOKEN or not OWNER_FILE:return
    p=Path(OWNER_FILE);p.parent.mkdir(parents=True,exist_ok=True);p.write_text(json.dumps({'pid':os.getpid(),'token':OWNER_TOKEN,'port':PORT}),encoding='utf-8')
def clear_owner():
    if OWNER_FILE:
        try: Path(OWNER_FILE).unlink(missing_ok=True)
        except Exception: pass

def load_model(model_id=MODEL_ID):
    global MODEL,TORCH,LOADED_ID
    with LOCK:
        if MODEL is not None and LOADED_ID==model_id:return
        release_model()
        import torch
        if not torch.cuda.is_available(): raise RuntimeError('Qwen3-TTS requires CUDA; PyTorch cannot see an NVIDIA GPU.')
        from qwen_tts import Qwen3TTSModel
        dtype=torch.bfloat16 if torch.cuda.is_bf16_supported() else torch.float16
        from download_qwen_models import model_source
        MODEL=Qwen3TTSModel.from_pretrained(model_source(model_id),device_map='cuda:0',dtype=dtype,attn_implementation=os.environ.get('AUTONEWS_QWEN3_ATTN','sdpa'))
        TORCH=torch;LOADED_ID=model_id

def release_model():
    global MODEL,LOADED_ID
    with LOCK:
        if MODEL is None:return False
        m=MODEL;MODEL=None;LOADED_ID=None;del m;gc.collect()
        if TORCH is not None and TORCH.cuda.is_available():TORCH.cuda.empty_cache()
        return True

def wav_bytes(audio,sr):
    import numpy as np
    a=np.asarray(audio,dtype=np.float32).reshape(-1); a=np.clip(a,-1,1); pcm=(a*32767).astype('<i2').tobytes();buf=io.BytesIO()
    with wave.open(buf,'wb') as w:w.setnchannels(1);w.setsampwidth(2);w.setframerate(int(sr));w.writeframes(pcm)
    return buf.getvalue()

def designed_voice(text,language,speaker):
    if speaker!='invisible-sun':raise ValueError('Unknown designed voice')
    # The reference is synthesized by VoiceDesign, never copied from film dialogue.
    PROFILE_DIR.mkdir(parents=True,exist_ok=True)
    ref=PROFILE_DIR/'invisible-sun-v1.wav'
    if not ref.is_file():
        load_model(DESIGN_ID)
        wavs,sr=MODEL.generate_voice_design(text=PROFILE_TEXT,language='English',instruct=PROFILE_INSTRUCT)
        tmp=ref.with_suffix('.tmp')
        tmp.write_bytes(wav_bytes(wavs[0],sr))
        os.replace(tmp,ref)
    load_model(BASE_ID)
    return MODEL.generate_voice_clone(text=text,language=language,ref_audio=str(ref),ref_text=PROFILE_TEXT)

def imported_voice(text,language,speaker):
    if not isinstance(speaker,str) or not re.fullmatch(r'[a-z0-9][a-z0-9-]{0,35}-[a-f0-9]{12}',speaker):
        raise ValueError('Invalid imported voice profile ID')
    directory=PROFILE_DIR/'imported'/speaker
    profile=json.loads((directory/'profile.json').read_text(encoding='utf-8'))
    ref=directory/'reference.wav'
    if profile.get('id')!=speaker or profile.get('authorized') is not True or not ref.is_file():
        raise ValueError('Imported voice is not available or authorized on this worker')
    xvector=profile.get('xvectorOnly') is True
    transcript=profile.get('transcript','')
    if not xvector and not transcript.strip():raise ValueError('Reference transcript required')
    load_model(BASE_ID)
    return MODEL.generate_voice_clone(text=text,language=language,ref_audio=str(ref),ref_text=None if xvector else transcript,x_vector_only_mode=xvector)

class H(BaseHTTPRequestHandler):
    def sendj(self,status,obj):
        d=json.dumps(obj,separators=(',',':')).encode();self.send_response(status);self.send_header('Content-Type','application/json');self.send_header('Content-Length',str(len(d)));self.end_headers();self.wfile.write(d)
    def body(self):return json.loads(self.rfile.read(int(self.headers.get('Content-Length','0'))).decode())
    def do_GET(self):
        if self.path.rstrip('/')=='/health':self.sendj(200,{'ok':True,'model':MODEL_ID,'model_loaded':MODEL is not None,'voice_design':True,'voice_clone':True,'gpu_release':True,'owner_token':OWNER_TOKEN or None});return
        self.sendj(404,{'ok':False,'error':'not found'})
    def do_POST(self):
        global MODEL
        try:
            path=self.path.rstrip('/')
            if path in ('/release-gpu','/release'):
                self.sendj(200,{'ok':True,'released':release_model(),'model_loaded':MODEL is not None});return
            if path=='/shutdown':
                p=self.body();token=str(p.get('token',''))
                if not OWNER_TOKEN or token!=OWNER_TOKEN:self.sendj(403,{'ok':False,'error':'owner token mismatch'});return
                self.sendj(200,{'ok':True,'shutdown':True});threading.Thread(target=SERVER.shutdown,daemon=True).start();return
            if path!='/synthesize':self.sendj(404,{'ok':False,'error':'not found'});return
            p=self.body();text=str(p.get('text','')).strip()
            if not text:raise ValueError('text is required')
            with LOCK:
                mode=p.get('mode','custom')
                if mode=='design':
                    wavs,sr=designed_voice(text,p.get('language','English'),p.get('speaker'))
                elif mode=='clone':
                    wavs,sr=imported_voice(text,p.get('language','English'),p.get('speaker'))
                elif mode=='custom':
                    load_model()
                    wavs,sr=MODEL.generate_custom_voice(text=text,language=p.get('language','English'),speaker=p.get('speaker','Ryan'),instruct=p.get('instruct','Speak clearly in a neutral news delivery.'))
                else:raise ValueError('Unknown narration mode')
            data=wav_bytes(wavs[0],sr);self.send_response(200);self.send_header('Content-Type','audio/wav');self.send_header('Content-Length',str(len(data)));self.end_headers();self.wfile.write(data)
        except Exception as e:traceback.print_exc();self.sendj(500,{'ok':False,'error':str(e)})
    def log_message(self,*args):pass

if __name__=='__main__':
    write_owner();SERVER=ThreadingHTTPServer((HOST,PORT),H);print(f'[qwen3-tts] listening on http://{HOST}:{PORT}',flush=True)
    try: SERVER.serve_forever()
    finally: release_model();SERVER.server_close();clear_owner()
