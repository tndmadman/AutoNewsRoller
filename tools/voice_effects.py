#!/usr/bin/env python3
"""Deterministic, duration-preserving postprocessing for AutoNewsRoller narration."""
import argparse
import numpy as np
import soundfile as sf
from scipy import signal

# (input low/high Hz, drive, output low/high Hz, AM depth/rate, delay1/2 seconds,
#   delay gains, wet mix). Masked/cinematic at 75 match the approved prototype.
PRESETS = {
    "masked": (100,3800,3.8,135,3200,.10,36,.021,.049,.18,-.08,.78),
    "cinematic": (100,3800,3.8,135,3200,.10,36,.021,.049,.18,-.08,.78),
    "radio": (250,3300,2.5,300,3000,.02,45,.012,.032,.06,0,.85),
    "digital": (140,4600,5.0,180,3900,.22,55,.014,.036,.22,-.12,.82),
    "deep": (65,3200,3.0,75,2600,.14,28,.032,.061,.23,-.09,.75),
}
def process(samples, sr, effect, intensity):
    if effect == "none" or intensity == 0:
        return samples.copy()
    if effect not in PRESETS or not 0 <= intensity <= 100:
        raise ValueError("Unsupported effect or intensity")
    if not np.isfinite(samples).all():
        raise ValueError("Invalid audio samples")
    peak = np.max(np.abs(samples))
    if peak < 1e-9:
        return samples.copy()
    x = samples.astype(np.float64) / (peak + 1e-9)
    lo,hi,drive,outlo,outhi,depth,rate,delay1,delay2,gain1,gain2,mix=PRESETS[effect]
    def bp(a,low,high):
        high=min(high,sr*.45)
        if not 0 < low < high: raise ValueError("Unsupported sample rate")
        return signal.sosfilt(signal.butter(2,[low,high],fs=sr,btype="bandpass",output="sos"),a,axis=0)
    def delayed(a,seconds):
        n=int(seconds*sr); d=np.zeros_like(a)
        if n==0:return a.copy()
        if n<len(a):d[n:]=a[:-n]
        return d
    wet=bp(np.tanh(drive*bp(x,lo,hi)),outlo,outhi)
    mod=1+depth*np.sin(2*np.pi*rate*np.arange(len(x))/sr)
    if x.ndim==2:mod=mod[:,None]
    wet=wet*mod
    full=(1-mix)*x+mix*wet+gain1*delayed(wet,delay1)+gain2*delayed(wet,delay2)
    # The previously approved sample is the 75% anchor, not an arbitrary new mix.
    scale=intensity/75.0
    out=x+scale*(full-x)
    return out/(np.max(np.abs(out))+1e-9)*.92

def main():
    ap=argparse.ArgumentParser()
    ap.add_argument("--input",required=True);ap.add_argument("--output",required=True)
    ap.add_argument("--effect",choices=["none",*PRESETS],required=True)
    ap.add_argument("--intensity",type=int,choices=range(101),required=True)
    args=ap.parse_args()
    audio,sr=sf.read(args.input)
    if len(audio)==0:raise ValueError("Empty audio")
    result=process(audio,sr,args.effect,args.intensity)
    if result.shape!=audio.shape or not np.isfinite(result).all():raise ValueError("Invalid effect result")
    sf.write(args.output,result,sr,subtype="PCM_16")
    info=sf.info(args.output)
    if info.frames!=len(audio) or info.samplerate!=sr or info.channels!=(1 if audio.ndim==1 else audio.shape[1]):
        raise ValueError("Voice effects changed audio duration or format")
if __name__=="__main__":main()
