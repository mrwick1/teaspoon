#!/usr/bin/env python3
"""Drives TalkBack on an emulator with real touches, and prints what it says. See README.md.

talkback.py <port> <steps...>
  on, off          turn TalkBack on or off
  start:<package>  open an app
  next, prev       swipe right or left
  up, down         swipe up or down
  tap              double tap: press the thing that has the focus
  touch:<x>,<y>    put a finger there, to hear what is below it
  menu             swipe down and right: the menu of TalkBack
  until:<text>     swipe right until TalkBack says the text
  back             the Back button
  shot:<file>      save a picture of the screen
"""
import re
import subprocess
import sys
import time

SERVICE='com.android.talkback/com.google.android.marvin.talkback.TalkBackService'
port=sys.argv[1]; A=['adb','-s','emulator-'+port]
def sh(c): return subprocess.run(A+['shell',c],capture_output=True,text=True).stdout
w,h=map(int,re.search(r'(\d+)x(\d+)',sh('wm size').splitlines()[-1]).groups())
def touch(x,y,down): subprocess.run(A+['emu','event','mouse',str(int(x)),str(int(y)),'0',str(down)],capture_output=True)
def swipe(x1,y1,x2,y2):
    for i in range(9): touch(x1+(x2-x1)*i/8,y1+(y2-y1)*i/8,1)
    touch(x2,y2,0)
def double():
    for _ in range(2): touch(w/2,h/2,1); time.sleep(.03); touch(w/2,h/2,0); time.sleep(.09)
def said(): return [s.strip() for s in re.findall(r'TalkBackSays: (.*)',sh('logcat -d -s TalkBackSays:I')) if s.strip()]
def do(step):
    sh('logcat -c')
    if step=='next': swipe(w*.2,h*.5,w*.8,h*.5)
    elif step=='prev': swipe(w*.8,h*.5,w*.2,h*.5)
    elif step=='down': swipe(w*.5,h*.35,w*.5,h*.65)
    elif step=='up': swipe(w*.5,h*.65,w*.5,h*.35)
    elif step=='tap': double()
    elif step=='menu':
        for x,y in [(.3,.3+i*.05) for i in range(8)]+[(.3+i*.07,.65) for i in range(9)]: touch(w*x,h*y,1)
        touch(w*.86,h*.65,0)
    elif step.startswith('touch:'):
        x,y=map(int,step[6:].split(','))
        for i in range(8): touch(x+i%2,y,1); time.sleep(.08)
        touch(x,y,0)
    elif step=='back': sh('input keyevent 4')
    elif step.startswith('start:'): sh(f'monkey -p {step[6:]} -c android.intent.category.LAUNCHER 1')
    elif step=='on': sh(f'settings put secure enabled_accessibility_services {SERVICE}; settings put secure accessibility_enabled 1')
    elif step=='off': sh("settings put secure enabled_accessibility_services ''; settings put secure accessibility_enabled 0")
    elif step.startswith('shot:'): open(step[5:],'wb').write(subprocess.run(A+['exec-out','screencap','-p'],capture_output=True).stdout)
    # Wait until it has said nothing new for a moment.
    last,since,end=None,time.time(),time.time()+8
    while time.time()<end and time.time()-since<.8:
        now=said()
        if now!=last: last,since=now,time.time()
        time.sleep(.15)
    print(f'{step:9}',' | '.join(last) or '(silent)',flush=True); return last
for step in sys.argv[2:]:
    if step.startswith('until:'):
        for _ in range(15):
            if any(step[6:].lower() in s.lower() for s in do('next')): break
        else: sys.exit('not reached: '+step)
    else: do(step)
