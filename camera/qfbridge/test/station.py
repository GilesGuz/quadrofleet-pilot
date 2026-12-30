"""Fake station: sends CRSF channel frames at 50 Hz to the simulator, following a script.
script lines: <t_seconds> <ch>=<us> ...   or   <t> stop / <t> start / <t> end"""
import socket, sys, time
def crc8(data):
    c=0
    for b in data:
        c^=b
        for _ in range(8):
            c=((c<<1)^0xD5)&0xFF if c&0x80 else (c<<1)&0xFF
    return c
def frame(us):
    ticks=[max(0,min(2047,round((u-1500)*8/5+992))) for u in us]
    bits=0; n=0; out=bytearray()
    for t in ticks:
        bits|=t<<n; n+=11
        while n>=8: out.append(bits&0xFF); bits>>=8; n-=8
    payload=bytes([0x16])+bytes(out)
    return bytes([0xC8,len(payload)+1])+payload+bytes([crc8(payload)])
script=[]
for line in open(sys.argv[1]):
    line=line.split('#')[0].split()
    if line: script.append((float(line[0]),line[1:]))
ch=[1500]*16; ch[2]=988; ch[4]=1000
names={'roll':0,'pitch':1,'thr':2,'yaw':3,'aux1':4,'aux2':5,'aux3':6,'aux4':7}
s=socket.socket(socket.AF_INET,socket.SOCK_DGRAM)
t0=time.time(); sending=True; i=0
while True:
    t=time.time()-t0
    while i<len(script) and script[i][0]<=t:
        for a in script[i][1]:
            if a=='stop': sending=False
            elif a=='start': sending=True
            elif a=='last': s.sendto(frame(ch),(__import__('os').environ['TARGET'],int(__import__('os').environ['TPORT']))); print('last frame',time.time()-t0,flush=True); sending=False
            elif a=='end': sys.exit(0)
            else:
                k,v=a.split('='); ch[names[k] if k in names else int(k)]=int(v)
        i+=1
    if sending: s.sendto(frame(ch),(__import__('os').environ.get('TARGET','127.0.0.1'),int(__import__('os').environ.get('TPORT','2225'))))
    time.sleep(0.02)
