import os,pty,tty,socket,subprocess,time,select,signal,threading,termios
B=os.getcwd()
def crc(b):
    c=0
    for x in b:
        c^=x
        for _ in range(8): c=((c<<1)^0xD5)&255 if c&128 else (c<<1)&255
    return c
def frame(i):
    p=bytes([0x16,i&255,i>>8])+bytes(20); return b'\xc8\x18'+p+bytes([crc(p)])
AT='#!/bin/sh\necho "+QENG: ok"\n'
port=27000
class R:
    def __init__(s,ver,name,cfg='',at=AT,sub=(),env={},keep=None):
        global port; port+=10; s.port=port; s.d=f'{B}/{ver}_{name}_{port}'; os.makedirs(s.d)
        s.m,s.s=pty.openpty(); tty.setraw(s.m); tty.setraw(s.s); os.set_blocking(s.m,False)
        src=open(ver+'.c').read()
        for a,b in [('/dev/ttyS2',os.ttyname(s.s)),('/root/config.txt',s.d+'/c'),('/tmp/qfbridge.status',s.d+'/st'),*sub]: src=src.replace(a,b.replace('@D',s.d))
        open(s.d+'/q.c','w').write(src); open(s.d+'/c','w').write(f'host=127.0.0.1\nCONTROL_PORT={port}\nCAM_INFO_PORT={port+1}\nHOLD_MS=300\n{cfg}\n')
        open(s.d+'/at_command','w').write(at); os.chmod(s.d+'/at_command',0o755)
        subprocess.check_call(['python3','-m','ziglang','cc','-O1','-w','-o',s.d+'/q',s.d+'/q.c'])
        s.tx=socket.socket(socket.AF_INET,socket.SOCK_DGRAM); s.info=socket.socket(socket.AF_INET,socket.SOCK_DGRAM); s.info.bind(('127.0.0.1',port+1)); s.info.setblocking(False)
        s.log=[]; s.env={**os.environ,'PATH':s.d+':'+os.environ['PATH'],**env}
    def start(s): s.q=subprocess.Popen([s.d+'/q'],env=s.env,stdout=subprocess.DEVNULL); time.sleep(.3)
    def send(s,i,ip='127.0.0.1',src=None):
        so=s.tx
        if src: so=socket.socket(socket.AF_INET,socket.SOCK_DGRAM); so.bind((src,0))
        so.sendto(frame(i),(ip,s.port))
    def read(s,t):
        e=time.time()+t; buf=getattr(s,'buf',b'')
        while time.time()<e:
            if select.select([s.m],[],[],.005)[0]:
                try: buf+=os.read(s.m,4096)
                except OSError: pass
                while len(buf)>=26 and buf[:3]==b'\xc8\x18\x16': s.log.append((time.time(),buf[3]|buf[4]<<8)); buf=buf[26:]
        s.buf=buf; return s
    def ids(s): r=[i for _,i in s.log]; s.log=[]; return r
    def st(s): return open(s.d+'/st').read()
    def end(s):
        t=time.time(); s.q.terminate()
        try: s.q.wait(3); r=f'{time.time()-t:.1f}s'
        except Exception: s.q.kill(); r='STUCK'
        return r
def rl(x):
    o=[]
    for i in x:
        if o and o[-1][0]==i:o[-1][1]+=1
        else:o.append([i,1])
    return ' '.join(f'{a}x{b}' for a,b in o) or 'nothing'
def warm(r,n=20):
    for i in range(n): r.send(1000+i); r.read(.02)

H=('#include <time.h>\n','#include <time.h>\n#include <errno.h>\n#include <stdlib.h>\n#include <fcntl.h>\n#include <unistd.h>\nstatic int tn;static int topen(const char*d,int f){if(access("@D/on",0)){errno=ENOENT;return -1;}return open(d,f);}\nstatic ssize_t twrite(int fd,const void*b,size_t n){tn++;const char*k=getenv("WK");if(k&&tn==atoi(getenv("WN"))){if(*k==\'e\'){errno=EAGAIN;return -1;}if(*k==\'x\'){errno=EIO;return -1;}return write(fd,b,8);}return write(fd,b,n);}\n')
W=('write(uart, f, FRAME_LEN)','twrite(uart, f, FRAME_LEN)')
def go(r,t): 
    r.read(t); return rl(r.ids())
for v in ('v13',):
    print('=====',v)
    for g in (.27,.299,.301,.33,.36,.6,1.2):
        r=R(v,'gap');r.start();warm(r);t=time.time();r.read(g-.02);r.ids()
        while time.time()-t<g-.02: pass
        r.send(5);print(f'gap {g*1000:.0f} ms then ONE frame ->',go(r,.6));r.end()
    r=R(v,'reopen',sub=[H,('open(UART_DEV, O_RDWR | O_NOCTTY | O_NONBLOCK | O_CLOEXEC)','topen(UART_DEV, O_RDWR | O_NOCTTY | O_NONBLOCK | O_CLOEXEC)')]);r.start();t0=time.time();open(r.d+'/on','w').close()
    while time.time()-t0<.58: r.read(.01)
    for i in range(4): r.send(i);r.read(.02)
    print('frames only while uart closed, then it opens ->',go(r,1.2),'| next frame:',end=' ');r.send(9);print(go(r,.3));r.end()
    for k,n in (('e','EAGAIN'),('s','8-byte write'),('x','EIO')):
        r=R(v,'w'+k,sub=[H,W],env={'WK':k,'WN':'1'});r.start();r.send(3);r.read(.3)
        b=r.buf; full=frame(3) in b or any(i==3 for _,i in r.log);print(f'first frame hits {n}, nothing after -> whole frame reached FC:',full);r.end()
    r=R(v,'baud',sub=[('    sh->uart_baud = (int)t.c_ospeed;','    t.c_ospeed=115200; sh->uart_baud = (int)t.c_ospeed;')]);r.start();warm(r,5);print('driver reports 115200: frames sent',len(r.ids()));time.sleep(.8);print('  ',[l for l in r.st().splitlines() if 'uart' in l]);r.end()
    r=R(v,'dup');r.start();q2=subprocess.Popen([r.d+'/q'],env=r.env,stdout=subprocess.PIPE);time.sleep(1);print('second copy:','still waiting' if q2.poll() is None else f'exited, {q2.stdout.read().decode().splitlines()[-1]}');r.q.kill();time.sleep(1.3);r.send(4);print('  first one killed, next frame ->',go(r,.2));q2.kill()
