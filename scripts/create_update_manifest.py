#!/usr/bin/env python3
"""Generate the small public-update manifest for an already signed Tag Finder APK.

No network, signing key, token, repo visibility or publication operation.
Attach this JSON and the matching APK only to an approved public release.
"""
import argparse
import hashlib
import json
import os
import pathlib
import re
import subprocess

PACKAGE = "dev.stannybyte.tiledogs"
MAX_APK_BYTES = 256 * 1024 * 1024
MANIFEST_NAME = "tag-finder-update.json"


def make_manifest(apk, badging):
    apk = pathlib.Path(apk)
    if not apk.is_file() or not re.fullmatch(r"TagFinder-[A-Za-z0-9._-]{1,80}\.apk", apk.name):
        raise ValueError("Expected a versioned TagFinder APK")
    match = re.search(r"^package: name='([^']+)' versionCode='([0-9]+)' versionName='([^']+)'", badging, re.M)
    if not match or match.group(1) != PACKAGE:
        raise ValueError("Wrong release package or APK metadata")
    code, name = int(match.group(2)), match.group(3)
    if not 0 < code <= 2**31 - 1 or not re.fullmatch(r"[A-Za-z0-9_-][A-Za-z0-9._-]{0,99}", name):
        raise ValueError("Invalid release version")
    size = apk.stat().st_size
    if not 0 < size <= MAX_APK_BYTES:
        raise ValueError("APK size outside updater bounds")
    digest = hashlib.sha256()
    actual = 0
    with apk.open("rb") as stream:
        while chunk := stream.read(64 * 1024):
            actual += len(chunk)
            if actual > size:
                raise ValueError("APK changed while reading")
            digest.update(chunk)
    if size != actual:
        raise ValueError("APK changed while reading")
    return {
        "schemaVersion": 1, "packageName": PACKAGE, "versionCode": code,
        "versionName": name, "apkName": apk.name, "size": size,
        "sha256": digest.hexdigest(),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=pathlib.Path)
    parser.add_argument("--sdk", type=pathlib.Path,
                        default=os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT"))
    parser.add_argument("--build-tools", default="37.0.0")
    parser.add_argument("--out", type=pathlib.Path)
    args = parser.parse_args()
    if not args.sdk:
        parser.error("Set ANDROID_HOME or pass --sdk")
    tools = pathlib.Path(args.sdk) / "build-tools" / args.build_tools
    out = args.out or args.apk.parent / MANIFEST_NAME
    if out.name != MANIFEST_NAME:
        parser.error(f"Output asset must be named {MANIFEST_NAME}")
    try:
        # Never print signer certificate subjects or tool responses.
        subprocess.run([str(tools / "apksigner"), "verify", str(args.apk)],
                       check=True, capture_output=True)
        badging = subprocess.run([str(tools / "aapt2"), "dump", "badging", str(args.apk)],
                                 text=True, check=True, capture_output=True).stdout
        manifest = make_manifest(args.apk, badging)
        with out.open("x", encoding="utf-8") as stream:
            json.dump(manifest, stream, sort_keys=True, indent=2)
            stream.write("\n")
    except (ValueError, OSError, subprocess.CalledProcessError) as e:
        parser.error(e.__class__.__name__ + ": APK verification or output creation failed")
    print("Update manifest generated; attach only to the matching approved public release.")


if __name__ == "__main__":
    main()
