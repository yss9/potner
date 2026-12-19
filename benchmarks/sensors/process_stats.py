"""Read counters of the validated local mysqld PID. Order documented in stdout."""
import ctypes as c
from ctypes import wintypes as w
import sys

class Io(c.Structure):
    _fields_=[(name,c.c_ulonglong) for name in ["reads","writes","other","read_bytes","write_bytes","other_bytes"]]
class Mem(c.Structure):
    _fields_=[("cb",w.DWORD),("faults",w.DWORD)]+[(name,c.c_size_t) for name in ["peak_ws","ws","pp","p","pnp","np","pf","ppf"]]
class MemoryStatus(c.Structure):
    _fields_=[("length",w.DWORD),("load",w.DWORD)]+[(name,c.c_ulonglong) for name in ["total","avail","pf","avail_pf","virtual","avail_virtual","extended"]]
pid=int(sys.argv[1])
kernel=c.WinDLL("kernel32",use_last_error=True)
kernel.OpenProcess.restype=w.HANDLE
h=kernel.OpenProcess(0x0410,False,pid)
if not h: raise c.WinError(c.get_last_error())
try:
    io=Io(); mem=Mem(); mem.cb=c.sizeof(mem)
    ram=MemoryStatus(); ram.length=c.sizeof(ram)
    for ret in [kernel.GetProcessIoCounters(w.HANDLE(h),c.byref(io)),c.WinDLL("psapi").GetProcessMemoryInfo(w.HANDLE(h),c.byref(mem),mem.cb),kernel.GlobalMemoryStatusEx(c.byref(ram))]:
        if not ret:raise c.WinError(c.get_last_error())
    print(io.read_bytes,io.write_bytes,io.reads,io.writes,mem.ws,ram.total)
finally:
    kernel.CloseHandle(w.HANDLE(h))
