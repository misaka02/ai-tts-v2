import glob, os, hashlib, shutil, subprocess, xml.etree.ElementTree as ET
root = r'E:\antigravity\workspace\ai-tts-v2'
tot = [0, 0, 0, 0]
for d in ['core-model/build/test-results/test', 'core-reader/build/test-results/test', 'core-engine/build/test-results/test',
          'app/build/test-results/testCloudDebugUnitTest', 'app/build/test-results/testFullDebugUnitTest']:
    t = [0, 0, 0, 0]
    for x in glob.glob(os.path.join(root, d, '*.xml')):
        e = ET.parse(x).getroot()
        for i, k in enumerate(('tests', 'failures', 'errors', 'skipped')):
            t[i] += int(e.attrib.get(k, 0))
    print(d, t)
    tot = [a + b for a, b in zip(tot, t)]
print('TOTAL', tot)
rel = os.path.join(root, 'antigravity-records', 'releases', 'v2.10.0-pre.1')
sdk = os.path.expandvars(r'%LOCALAPPDATA%\Android\Sdk\build-tools')
aps = sorted(glob.glob(os.path.join(sdk, '*', 'apksigner.bat')))
aapt2 = sorted(glob.glob(os.path.join(sdk, '*', 'aapt2.exe')))
for fl in ('cloud', 'full'):
    src = os.path.join(root, 'app', 'build', 'outputs', 'apk', fl, 'release', f'app-{fl}-release.apk')
    dst = os.path.join(rel, f'ai-tts-v2-v2.10.0-pre.1-{fl}-r8-signed.apk')
    shutil.copyfile(src, dst)
    h = hashlib.sha256(open(dst, 'rb').read()).hexdigest()
    print(fl, os.path.getsize(dst), h)
    if aps:
        out = subprocess.run([aps[-1], 'verify', '--print-certs', dst], capture_output=True, text=True, shell=True)
        print(out.returncode, [l for l in out.stdout.splitlines() if 'SHA-256' in l or 'Verifies' in l], out.stderr[:200])
    if aapt2:
        print(subprocess.run([aapt2[-1], 'dump', 'badging', dst], capture_output=True, text=True).stdout.splitlines()[0])
