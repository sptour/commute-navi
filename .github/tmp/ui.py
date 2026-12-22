import subprocess,time,json,re,os,shlex
os.makedirs('shots',exist_ok=True)
PK='kr.sptour.commutenavi'
def sh(c,check=False):
    r=subprocess.run(['adb','shell',c],capture_output=True,text=True); return r.stdout+r.stderr
def adb(*a): print(subprocess.run(['adb',*a],capture_output=True,text=True))
adb('install','android/app/build/outputs/apk/debug/app-debug.apk'); adb('root'); time.sleep(4); adb('wait-for-device')
for p in ['ACCESS_FINE_LOCATION','ACCESS_COARSE_LOCATION','POST_NOTIFICATIONS']: print(sh(f'pm grant {PK} android.permission.{p}'))
sh(f'appops set {PK} SYSTEM_ALERT_WINDOW allow'); sh(f'dumpsys deviceidle whitelist +{PK}')
route=json.dumps(dict(id='r1',name='테스트 노선',maxVia=5,stops=[dict(name=n,time=t,lat=37.5+i*.02,lng=127.0) for i,(n,t) in enumerate([('시청역 3번 출구','06:15'),('서울역','06:25'),('본사 정문','06:50')])]),ensure_ascii=False)
def start():
    print(sh(f"am start -n {PK}/kr.commutenavi.MainActivity")); time.sleep(5)
    print(sh(f"am start-foreground-service -n {PK}/kr.commutenavi.TripService -a start --ei seg 0 --es route {shlex.quote(route)}"))
    adb('emu','geo','fix','127.0','37.49'); time.sleep(6); sh('input keyevent HOME'); time.sleep(4)
def shot(n): open(f'shots/{n}.png','wb').write(subprocess.run(['adb','exec-out','screencap','-p'],capture_output=True).stdout)
def nodes():
    o=sh('uiautomator dump --windows /sdcard/w.xml'); x=sh('cat /sdcard/w.xml'); d={}
    for m in re.finditer(r'text="([^"]+)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',x):
        a=list(map(int,m.groups()[1:])); d[m[1]]=((a[0]+a[2])//2,(a[1]+a[3])//2)
    if not d: print('DUMP',o,x[:300])
    return d
def tap(p): sh(f'input tap {p[0]} {p[1]}')
def running(): return 'TripService' in sh(f'dumpsys activity services {PK}')
bad=0
def ck(n,ok):
    global bad; bad+=not ok; print('PASS' if ok else 'FAIL',n)
start(); shot(1); n=nodes(); print(n); ck('running',running()); E=n['■ 종료하기']
tap(E); time.sleep(.8); shot(2); q=nodes(); print(q); ck('ask shown','운행을 종료할까요?' in q and '■ 종료하기' not in q)
Y=q['종료'];N=q['계속 운행']
time.sleep(5); tap(E); time.sleep(1.2); tap(Y); time.sleep(1.2); shot(3)
import base64
from PIL import Image
for k,b in ((1,(0,150,720,780)),(2,(0,150,720,780)),(3,(0,0,1080,2400))):
    im=Image.open(f'shots/{k}.png').convert('RGB').crop(b)
    if k==3: im=im.resize((540,1200))
    im.save('o.jpg',quality=88); d=base64.b64encode(open('o.jpg','rb').read()).decode()
    for j in range(0,len(d),3000): print(f'IMG{k}:'+d[j:j+3000])
