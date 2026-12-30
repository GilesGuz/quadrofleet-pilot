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
port=25000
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
for v in ('v11','v12'):
    print('=====',v)
    r=R(v,'late');r.start();warm(r);r.read(.6);r.ids();r.send(1);r.read(.6);print('one late frame after silence ->',rl(r.ids()));print('  exit',r.end())
    r=R(v,'burst');r.start();warm(r);r.ids();r.q.send_signal(signal.SIGSTOP);[r.send(i) for i in range(1,19)];time.sleep(.3);r.q.send_signal(signal.SIGCONT);r.read(.02);print('18 frames at once ->',rl(r.ids()));r.end()
    r=R(v,'sender');r.start();warm(r);r.ids();r.send(7,src='127.0.0.2');r.read(.02);print('wrong sender ->',rl(r.ids()));time.sleep(1.1);print('  ',[l for l in r.st().splitlines() if 'sender' in l or 'rejected' in l]);r.end()
    r=R(v,'temp',sub=[('/sys/devices/virtual/mstar/msys/TEMP_R','@D/fifo')]);os.mkfifo(r.d+'/fifo');r.start()
    t0=time.time();
    for i in range(150): r.send(i); r.read(.02)
    x=r.ids();print('temperature read hangs: frames through',len(set(x)),'of 150, exit',r.end())
    r=R(v,'file',sub=[('fopen(STATUS_FILE','(mkfifo(STATUS_FILE,0600),fopen)(STATUS_FILE'),('#include <time.h>','#include <time.h>\n#include <sys/stat.h>')]);r.start()
    for i in range(150): r.send(i); r.read(.02)
    x=r.ids();print('status file write hangs: frames through',len(set(x)),'of 150, exit',r.end())
    for w,a in (('query','ioctl(fd, TCGETS2, &t)'),('set','ioctl(fd, TCSETS2, &t)')):
        r=R(v,'uart'+w,sub=[(a,'(errno=EIO,-1)')]);at=termios.tcgetattr(r.s);at[3]|=termios.ECHO;termios.tcsetattr(r.s,termios.TCSANOW,at);r.start();os.write(r.m,b'hello');r.read(.1);e=getattr(r,'buf',b'');warm(r,5);print(f'uart {w} fails: echoed {e!r}, frames sent',len(r.ids()));r.buf=b'';time.sleep(1);print('  ',[l for l in r.st().splitlines() if 'uart' in l]);r.end()
    r=R(v,'two');r.start();q2=subprocess.Popen([r.d+'/q'],env=r.env,stdout=subprocess.DEVNULL);time.sleep(1.2);
    n=subprocess.run(['ss','-lun'],capture_output=True,text=True).stdout.count(f':{r.port} ');print('second copy: sockets on the control port',n);q2.terminate();r.end()
    r=R(v,'full');r.start();
    for i in range(3000): r.send(i); time.sleep(.0004)
    time.sleep(.3);r.read(.3);r.ids();r.buf=b'';warm(r);x=r.ids();print('uart jammed then freed: next frames',rl(x)[:60]);time.sleep(1);print('  ',[l for l in r.st().splitlines() if 'cut off' in l]);r.end()
    r=R(v,'normal');r.start();os.write(r.m,b'\xc8\x04\x08\x01\x02'+bytes([crc(b'\x08\x01\x02')]));
    T=time.time();tel=0
    for i in range(400): r.send(i); r.read(.02)
    x=[t for t,_ in r.log];n=len(set(r.ids()));g=max(b-a for a,b in zip(x,x[1:]));L=time.time();r.read(.7);tl=[t for t,_ in r.log];m=0
    try:
        while 1: m+=1; last=r.info.recv(999)
    except BlockingIOError: pass
    print(f'normal: {n}/400, longest gap {g*1000:.0f} ms, silent after {(tl[-1]-L)*1000+20:.0f} ms, info datagrams {m-1}, last {last}');print(r.st());r.q.kill();time.sleep(.3)
    print('after kill -9, processes left:',subprocess.run(['pgrep','-fc',r.d+'/q'],capture_output=True,text=True).stdout.strip())
