"""Dependency-free native Android build for GhostPlane (SDK 34, build-tools 34.0.0, JDK 21)."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import secrets
import subprocess
import zipfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parent
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--unsigned', action='store_true')
args = parser.parse_args()

SDK = Path(os.environ.get('ANDROID_HOME', str(Path.home() / 'Android/Sdk')))
JAVA = Path(os.environ.get('JAVA_HOME', '')) / 'bin' if os.environ.get('JAVA_HOME') else Path('/etc/profiles/per-user/xuanmojinxue/bin')
TOOLS = SDK / 'build-tools/34.0.0'
JAR = SDK / 'platforms/android-34/android.jar'
BUILD = ROOT / '.build'
BUILD.mkdir(parents=True, exist_ok=True)
PRIVATE = ROOT / 'private'
DIST = ROOT / 'dist'
DIST.mkdir(exist_ok=True)


def run(*cmd):
    subprocess.run([str(x) for x in cmd], check=True)


def binary(directory, name):
    return directory / name


signing = PRIVATE / 'signing.json'
key = PRIVATE / 'signing.p12'
password_file = PRIVATE / 'signing.password'
if not args.unsigned:
    if not signing.exists():
        PRIVATE.mkdir(exist_ok=True)
        password = secrets.token_urlsafe(24)
        signing.write_text(json.dumps({'password': password}), encoding='utf8')
    password = json.loads(signing.read_text(encoding='utf8'))['password']
    password_file.write_text(password, encoding='utf8')
    if not key.exists():
        run(binary(JAVA, 'keytool'), '-genkeypair', '-keystore', key, '-storetype', 'PKCS12',
            '-storepass:file', password_file, '-keypass:file', password_file, '-alias', 'ghostplane',
            '-keyalg', 'RSA', '-keysize', '3072', '-validity', '10000',
            '-dname', 'CN=GhostPlane, O=GhostPlane, C=CN')

# 1. Compile LanProxyServer -> assets/lanproxy.dex
lp_classes = BUILD / 'lp_classes'
lp_dex = BUILD / 'lp_dex'
for p in (lp_classes, lp_dex):
    p.mkdir(exist_ok=True)
for p in lp_classes.rglob('*.class'):
    p.unlink()
for p in lp_dex.rglob('*.dex'):
    p.unlink()
run(binary(JAVA, 'javac'), '-encoding', 'UTF-8', '-source', '11', '-target', '11',
    '-d', lp_classes, ROOT / 'tools/LanProxyServer.java')
run(binary(JAVA, 'java'), '-cp', TOOLS / 'lib/d8.jar', 'com.android.tools.r8.D8',
    '--min-api', '26', '--output', lp_dex, lp_classes / 'io/github/ghostplane/LanProxyServer.class')
(ROOT / 'assets/lanproxy.dex').write_bytes((lp_dex / 'classes.dex').read_bytes())

# 2. Compile & link Android resources + assets
resources = BUILD / 'resources.zip'
generated = BUILD / 'generated'
classes = BUILD / 'classes'
dex = BUILD / 'dex'
for p in (generated, classes, dex):
    p.mkdir(exist_ok=True)
for folder, pattern in ((classes, '*.class'), (dex, '*.dex')):
    for p in folder.rglob(pattern):
        p.unlink()

run(binary(TOOLS, 'aapt2'), 'compile', '--dir', ROOT / 'res', '-o', resources)
unsigned = BUILD / 'unsigned.apk'
run(binary(TOOLS, 'aapt2'), 'link', '-I', JAR, '--manifest', ROOT / 'AndroidManifest.xml',
    '-A', ROOT / 'assets', '--java', generated, '-o', unsigned, resources)

sources = list((ROOT / 'src').rglob('*.java')) + list(generated.rglob('*.java'))
argfile = BUILD / 'sources.txt'
argfile.write_text('\n'.join('"' + str(p) + '"' for p in sources), encoding='utf8')
run(binary(JAVA, 'javac'), '-encoding', 'UTF-8', '-source', '11', '-target', '11',
    '-classpath', str(JAR), '-d', classes, '@' + str(argfile))

class_jar = BUILD / 'classes.jar'
with zipfile.ZipFile(class_jar, 'w') as z:
    for p in classes.rglob('*.class'):
        z.write(p, p.relative_to(classes).as_posix())

run(binary(JAVA, 'java'), '-cp', TOOLS / 'lib/d8.jar', 'com.android.tools.r8.D8',
    '--min-api', '26', '--lib', JAR, '--output', dex, class_jar)

with zipfile.ZipFile(unsigned, 'a') as z:
    for p in dex.glob('classes*.dex'):
        z.write(p, p.name)

aligned = BUILD / 'aligned.apk'
run(binary(TOOLS, 'zipalign'), '-p', '-f', '4', unsigned, aligned)
if args.unsigned:
    print(json.dumps({'unsignedApk': str(aligned)}))
    raise SystemExit(0)

version = ET.parse(ROOT / 'AndroidManifest.xml').getroot().get('{http://schemas.android.com/apk/res/android}versionName')
apk = DIST / f'GhostPlane-v{version}.apk'
run(binary(JAVA, 'java'), '-jar', TOOLS / 'lib/apksigner.jar', 'sign', '--ks', key,
    '--ks-key-alias', 'ghostplane', '--ks-pass', 'file:' + str(password_file),
    '--out', apk, aligned)
run(binary(JAVA, 'java'), '-jar', TOOLS / 'lib/apksigner.jar', 'verify', '--print-certs', apk)
print(json.dumps({'apk': str(apk), 'bytes': apk.stat().st_size,
                  'sha256': hashlib.sha256(apk.read_bytes()).hexdigest()}))
