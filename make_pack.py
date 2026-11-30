#!/usr/bin/env python3
"""Create a bounded, timestamp-indexed alpha-mask pack from explicit RGBA masks.
No automatic segmentation is implied; each input PNG must already be a subject matte.
"""
import argparse, hashlib, json, zipfile
from pathlib import Path
from PIL import Image
from io import BytesIO

def make_pack(manifest, video, masks, output, indices=None):
    m=json.loads(Path(manifest).read_text()); pts=m['ptsUs']; w,h=m['width'],m['height']; duration=m['durationUs']; sha=m['sha256']
    if not (1<=w<=4096 and 1<=h<=4096 and w*h<=4_194_304 and 0<len(pts)<=21600 and 0<duration<=720_000_000 and all(type(t)==int and 0<=t<duration for t in pts) and all(a<b for a,b in zip(pts,pts[1:]))): raise ValueError('Invalid source timeline')
    with open(video,'rb') as source:
        if hashlib.file_digest(source,'sha256').hexdigest()!=sha: raise ValueError('Source video hash mismatch')
    masks=[Path(p) for p in masks]
    if not masks or len(masks)>len(pts): raise ValueError('Invalid mask count')
    if indices is None:
        if len(masks)==1: indices=[0]*len(pts)
        elif len(masks)==len(pts): indices=list(range(len(pts)))
        else: raise ValueError('Supply one static mask, one per frame, or an explicit index mapping')
    if len(indices)!=len(pts) or any(type(i)!=int or not 0<=i<len(masks) for i in indices): raise ValueError('Bad mapping')
    temp=Path(str(output)+'.tmp'); refs={}; remap=[]; total=0
    try:
        with zipfile.ZipFile(temp,'w',compression=zipfile.ZIP_DEFLATED,compresslevel=5) as z:
            for p in masks:
                with Image.open(p) as im:
                    if im.size!=(w,h) or 'A' not in im.getbands(): raise ValueError(f'Wrong mask geometry or missing alpha: {p}')
                    alpha=im.getchannel('A'); lo,hi=alpha.getextrema()
                    if hi==0 or lo==255: raise ValueError(f'Empty or fully opaque mask: {p}')
                    matte=Image.new('RGBA',(w,h),(255,255,255,255)); matte.putalpha(alpha); b=BytesIO(); matte.save(b,format='PNG'); data=b.getvalue()
                key=hashlib.sha256(data).digest()
                if key not in refs:
                    total+=len(data)
                    if len(data)>4_194_304 or total>134_217_728: raise ValueError('Mask pack exceeds memory/storage budget')
                    refs[key]=len(refs); z.writestr(f'masks/{refs[key]}.png',data)
                remap.append(refs[key])
            z.writestr('manifest.properties',f'schema=1\nsha256={sha}\nwidth={w}\nheight={h}\ndurationUs={duration}\ncount={len(pts)}\nunique={len(refs)}\n')
            z.writestr('timeline.tsv',''.join(f'{t}\t{remap[i]}\n' for t,i in zip(pts,indices)))
        temp.replace(output)
    finally: temp.unlink(missing_ok=True)
    print(f'{len(pts)} timestamps, {len(refs)} unique masks, {Path(output).stat().st_size} bytes')

if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--timeline',required=True);p.add_argument('--video',required=True);p.add_argument('--masks',nargs='+',required=True);p.add_argument('--mapping',help='JSON list of zero-based mask indices (one per video frame)');p.add_argument('--output',required=True);a=p.parse_args();make_pack(a.timeline,a.video,a.masks,a.output,json.loads(Path(a.mapping).read_text()) if a.mapping else None)
