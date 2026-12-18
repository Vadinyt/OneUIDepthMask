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
edit('app/build.gradle.kts','versionCode = 2000','versionCode = 2033')
edit('app/build.gradle.kts','versionName = "2.0.0"','versionName = "2.0.0-oneuidepth-0.6.11-transition"')
edit('app/src/main/AndroidManifest.xml','android:label="Dressroom Advanced"','android:label="OneUIDepthMask (Dressroom Advanced)"')
edit('app/src/main/AndroidManifest.xml','        <provider android:name=".SettingsProvider"', '        <provider android:name=".VideoDepthBroker" android:authorities="dev.denver.dressroomadvanced.video_depth" android:exported="true" android:directBootAware="true" android:process=":video_depth"/>\n        <provider android:name=".SettingsProvider"')
edit('app/src/main/res/values/strings.xml','Your lockscreen, your way!','Unofficial diagnostic modification of BlueOutside / Dressroom Advanced. Source: https://github.com/BlueOutside/Dressroom-Advanced')
print('Prepared unofficial diagnostic build; package identity unchanged, video rendering disabled without calibration.')
