#!/usr/bin/env python3
"""Patch pinned upstream and identify the unofficial diagnostic build."""
from pathlib import Path
import subprocess, sys
root=Path(sys.argv[1]).resolve()
subprocess.run([sys.executable,str(Path(__file__).with_name('apply.py')),str(root)],check=True)
subprocess.run([sys.executable,str(Path(__file__).with_name('apply.py')),str(root),'--write'],check=True)

def edit(path, old, new):
    p=root/path
    s=p.read_text(encoding='utf-8')
    if s.count(old)!=1: raise RuntimeError(f'Unexpected anchor: {path} {old}')
    p.write_text(s.replace(old,new,1), encoding='utf-8')
edit('app/build.gradle.kts','versionCode = 2000','versionCode = 2012')
edit('app/build.gradle.kts','versionName = "2.0.0"','versionName = "2.0.0-oneuidepth-0.5.0-perf"')
edit('app/src/main/AndroidManifest.xml','android:label="Dressroom Advanced"','android:label="OneUIDepthMask (Dressroom Advanced)"')
edit('app/src/main/AndroidManifest.xml','        <provider android:name=".SettingsProvider"', '        <provider android:name=".VideoDepthBroker" android:authorities="dev.denver.dressrkÛXY˜[˜ÙYšY[×Ù\ˆ[™›ÚY™^ÜYHYHˆ[™›ÚY™\™XÝ›ÛÝ]Ø\™OHYHˆ[™›ÚYœ›ØÙ\ÜÏHŽšY[×Ù\‹Ï—ˆ›ÝšY\ˆ[™›ÚY›˜[YOH‹”Ù][™ÜÔ›ÝšY\ˆ‰ÊB™Y]
	Ø\ÜÜ˜ËÛXZ[‹Ü™\ËÝ˜[Y\ËÜÝš[™ÜËž[	Ë	Ö[Ý\ˆØÚÜØÜ™Y[‹[Ý\ˆØ^HIË	Õ[›Ù™šXÚX[XYÛ›ÜÝXÈ[ÙYšXØ][ÛˆÙˆ›YSÝ]ÚYHÈ™\ÜÜ›ÛÛHY˜[˜ÙYˆÛÝ\˜ÙNˆÎ‹ËÙÚ]X‹˜ÛÛKÐ›YSÝ]ÚYKÑ™\ÜÜ›ÛÛKPY˜[˜ÙY	ÊBœš[
	Ô™\\™Y[›Ù™šXÚX[XYÛ›ÜÝXÈZ[ÈXÚØYÙHY[]H[˜Ú[™ÙYšY[È™[™\š[™È\ØX›YÚ]Ý]Ø[Xœ˜][Û‹‰ÊB