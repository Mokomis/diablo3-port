"""Build the side-by-side Odin test app with SDK 35 and the v0.2.27 native runtime."""
from pathlib import Path
from tempfile import TemporaryDirectory
from zipfile import ZipFile, ZIP_DEFLATED
import os, subprocess, sys, hashlib, shutil, secrets

ROOT = Path(__file__).resolve().parents[1]
ANDROID = ROOT / 'dm/android'
MAIN = ANDROID / 'app/src/main'
RUNTIME = ROOT / 'tools/.runtime'
SDK = Path(os.getenv('ANDROID_HOME', Path.home()/'Library/Android/sdk'))
BT = SDK / 'build-tools/35.0.0'
JAR = SDK / 'platforms/android-35/android.jar'
JAVA = Path(os.environ['JAVA_HOME'])/'bin'
PKG = 'org.diablo3.odin'
JAVA_PKG = 'com.xiaoboluo.d2r'
BASE = RUNTIME / 'Diablo3-Mobile-v0.2.27-arm64.apk'
LIBDM = RUNTIME / 'build-arm64/libdm.so'
REVISION = 13
VERSION_CODE = 10022700 + REVISION
VERSION_NAME = f'0.2.27-odin.{REVISION}'
OUT = ROOT / f'artifacts/D3-Odin-0.2.27-r{REVISION}.apk'
EXPECTED = '9cd72891ee1420f9c64b5055dcda34667a5fc8e30daf9de876bcc9ee2e4fc7dc'

def run(*args):
    subprocess.run(list(map(str,args)), check=True)

def build(d):
    if hashlib.sha256(BASE.read_bytes()).hexdigest()!=EXPECTED:
        sys.exit('Expected the standard v0.2.27 ARM64 release APK.')
    if not LIBDM.exists():
        sys.exit(f'Missing native runtime {LIBDM}; build target dm first.')
    OUT.parent.mkdir(exist_ok=True)
    res=d/'res'
    shutil.copytree(MAIN/'res',res)
    run(sys.executable,ANDROID/'tools/gen_strings.py','--output',res,'--app-name','D3 Odin')
    (res/'mipmap-nodpi').mkdir(exist_ok=True)
    shutil.copy(ANDROID/'d3/icon.png',res/'mipmap-nodpi/ic_launcher.png')
    shutil.copy(ANDROID/'d3/icon.png',res/'mipmap-nodpi/ic_launcher_fg.png')
    (res/'values').mkdir(exist_ok=True)
    (res/'values/ic_launcher_bg.xml').write_text(
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<resources><color name="ic_launcher_bg">#040203</color></resources>\n')
    (res/'drawable').mkdir(exist_ok=True)
    (res/'drawable/ic_launcher_fg_inset.xml').write_text(
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<inset xmlns:android="http://schemas.android.com/apk/res/android"\n'
        '    android:drawable="@mipmap/ic_launcher_fg"\n'
        '    android:inset="14%" />\n')
    (res/'mipmap-anydpi-v26').mkdir(exist_ok=True)
    (res/'mipmap-anydpi-v26/ic_launcher.xml').write_text(
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
        '    <background android:drawable="@color/ic_launcher_bg" />\n'
        '    <foreground android:drawable="@drawable/ic_launcher_fg_inset" />\n'
        '</adaptive-icon>\n')
    xml=(MAIN/'AndroidManifest.xml').read_text().replace('<manifest ',f'<manifest package="{PKG}" ',1)
    xml=xml.replace('android:name=".','android:name="'+JAVA_PKG+'.')
    manifest=d/'AndroidManifest.xml'
    manifest.write_text(xml)
    gen=d/'gen'
    gen.mkdir()
    run(BT/'aapt2','compile','--legacy','--dir',res,'-o',d/'res.zip')
    apk=d/'unsigned.apk'
    run(BT/'aapt2','link','-I',JAR,'--manifest',manifest,'--java',gen,'--custom-package',JAVA_PKG,
        '--version-code',VERSION_CODE,'--version-name',VERSION_NAME,'--min-sdk-version',31,
        '--target-sdk-version',36,'-o',apk,d/'res.zip')
    product=(ROOT/'dm/PRODUCT').read_text().splitlines()[0]
    (gen/'BuildConfig.java').write_text(f"""package {JAVA_PKG};
public final class BuildConfig {{
    public static final boolean DEBUG=false;
    public static final String APPLICATION_ID="{PKG}", DM_GAME="d3", DM_PRODUCT="{product}", VERSION_NAME="{VERSION_NAME}";
    public static final int VERSION_CODE={VERSION_CODE};
}}
""")
    classes=d/'classes'
    classes.mkdir()
    run(JAVA/'javac','--release','17','-encoding','UTF-8','-cp',JAR,'-d',classes,
        *sorted((MAIN/'java').rglob('*.java')),*gen.rglob('*.java'))
    run(JAVA/'jar','cf',d/'classes.jar','-C',classes,'.')
    run(BT/'d8','--release','--min-api',31,'--lib',JAR,'--output',d,d/'classes.jar')
    with ZipFile(apk,'a',compression=ZIP_DEFLATED) as dest, ZipFile(BASE) as src:
        for p in d.glob('classes*.dex'): dest.write(p,p.name)
        dest.write(LIBDM,'lib/arm64-v8a/libdm.so')
        local_assets = {p.relative_to(MAIN).as_posix(): p for p in (MAIN / 'assets').rglob('*') if p.is_file()} if (MAIN / 'assets').is_dir() else {}
        for entry in src.namelist():
            if entry=='lib/arm64-v8a/libdm.so' or entry in local_assets: continue
            if entry.startswith(('lib/arm64-v8a/','assets/')): dest.writestr(entry,src.read(entry))
        for entry, path in local_assets.items():
            dest.write(path, entry)
    run(BT/'zipalign','-f','4',apk,d/'aligned.apk')
    key=RUNTIME/'odin-local.p12'
    pw=RUNTIME/'odin-local.pass'
    if not key.exists():
        if not pw.exists(): pw.write_text(secrets.token_urlsafe(30)+'\n')
        run(JAVA/'keytool','-genkeypair','-alias','odin','-keystore',key,'-storetype','PKCS12',
            '-storepass:file',pw,'-keyalg','RSA','-keysize',3072,'-validity',10000,'-dname','CN=Odin local test')
    run(BT/'apksigner','sign','--ks',key,'--ks-pass','file:'+str(pw),'--out',OUT,d/'aligned.apk')
    run(BT/'apksigner','verify','--verbose',OUT)
    print(OUT)

if __name__=='__main__':
    os.umask(0o077)
    with TemporaryDirectory() as tmp: build(Path(tmp))
