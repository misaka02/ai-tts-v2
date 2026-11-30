import subprocess, sys, os, re
ADB = os.path.expandvars(r"%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe")
S = ["-s", "emulator-16554"]
OUT = r"E:\antigravity\workspace\ai-tts-v2\antigravity-records\screenshots\v2.10.0-pre.1"

def adb(*a, check=False):
    r = subprocess.run([ADB] + S + list(a), capture_output=True)
    return r.stdout.decode("utf-8", "replace") + r.stderr.decode("utf-8", "replace")

def shot(name):
    adb("shell", "screencap", "-p", "/sdcard/s.png")
    p = os.path.join(OUT, name)
    adb("pull", "/sdcard/s.png", p)
    ok = open(p, "rb").read(8) == b"\x89PNG\r\n\x1a\n"
    print(name, os.path.getsize(p), "PNG" if ok else "BAD")

def dump():
    adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
    x = adb("shell", "cat", "/sdcard/ui.xml")
    for m in re.finditer(r'text="([^"]*)"[^>]*content-desc="([^"]*)"[^>]*clickable="(\w+)"[^>]*bounds="(\[[^"]*)"', x):
        if m.group(1) or m.group(2):
            print(repr(m.group(1)), repr(m.group(2)), m.group(3), m.group(4))

if __name__ == "__main__":
    c = sys.argv[1]
    if c == "shot": shot(sys.argv[2])
    elif c == "dump": dump()
    elif c == "tap": adb("shell", "input", "tap", sys.argv[2], sys.argv[3])
    elif c == "adb": print(adb(*sys.argv[2:]))
