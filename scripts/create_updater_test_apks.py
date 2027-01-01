#!/usr/bin/env python3
"""Generate tiny non-executable APK fixtures using throwaway TEST signers.
No real app/signing material, account data or existing keystore is used.
Only use the fixtures in Android instrumentation; do not install/publish them.
"""
import argparse
from pathlib import Path
import subprocess
import tempfile

def run(*args):
    subprocess.run([str(arg) for arg in args], check=True, stdout=subprocess.DEVNULL,
                   stderr=subprocess.DEVNULL)

def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("--sdk",required=True,type=Path)
    parser.add_argument("--output",required=True,type=Path)
    parser.add_argument("--keytool",default="keytool")
    parser.add_argument("--build-tools",default="36.0.0")
    args=parser.parse_args()
    tools=args.sdk/"build-tools"/args.build_tools
    platform=args.sdk/"platforms"/"android-37.0"/"android.jar"
    args.output.mkdir(parents=True,exist_ok=True)
    if not platform.is_file(): raise SystemExit("Android 37.0 SDK required")
    with tempfile.TemporaryDirectory(prefix="tagfinder-updater-test-") as temp:
        root=Path(temp)
        # Deliberately public, disposable TEST password, never an update signing key.
        passwd="synthetic-test-only"
        for signer in ("one","two"):
            run(args.keytool,"-genkeypair","-keystore",root/f"{signer}.p12",
                "-storetype","PKCS12","-storepass",passwd,"-keypass",passwd,
                "-alias","fixture","-keyalg","RSA","-keysize","2048","-validity","3650",
                "-dname",f"CN=Disposable Test {signer}")
        package="dev.example.tagfinder.fixture"
        for filename,pkg,version,minimum,signer in [
            ("baseline",package,9,33,"one"),
            ("upgrade",package,10,33,"one"),
            ("wrong-signer",package,10,33,"two"),
            ("wrong-package","dev.example.unrelated.fixture",10,33,"one"),
            ("old-version",package,9,33,"one"),
            ("future-sdk",package,10,38,"one"),
        ]:
            manifest=root/"AndroidManifest.xml"
            manifest.write_text(f'<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="{pkg}" android:versionCode="{version}" android:versionName="{version}"><uses-sdk android:minSdkVersion="{minimum}" android:targetSdkVersion="37"/><application android:hasCode="false" android:label="Synthetic updater fixture"/></manifest>')
            unsigned=root/"unsigned.apk"
            run(tools/"aapt2","link","--manifest",manifest,"-I",platform,"-o",unsigned)
            out=args.output/f"{filename}.apk"
            if out.exists(): raise SystemExit(f"Fixture already exists: {out.name}; choose an empty output folder")
            run(tools/"apksigner","sign","--ks",root/f"{signer}.p12","--ks-key-alias","fixture",
                "--ks-pass",f"pass:{passwd}","--key-pass",f"pass:{passwd}","--out",out,unsigned)
            run(tools/"apksigner","verify","--min-sdk-version","33",out)
            # apksigner may generate optional v4 signature sidecars. Test archives
            # need only v2/v3 signatures, and no additional key material.
            Path(str(out)+".idsig").unlink(missing_ok=True)
    print("Generated six synthetic signed, non-executable APKs.")
if __name__=="__main__": main()
