#!/usr/bin/env python3
"""Assemble the stitched Paper server jar.

    assemble.py --official <official-paperclip.jar> \
                --bootstrap-classes <dir-with-io/kuisa/Bootstrap.class> \
                --payload <payload.jar> \
                --out <server.jar> \
                [--key <secret>]

What it produces:

    server.jar
      <official paperclip entries, byte for byte>
      io/kuisa/Bootstrap.class    <- new Main-Class
      kuisa/payload.bin           <- AES-CBC encrypted proxy payload

Because the patch file, versions.list, patches.list and download-context are the
official ones, the file the launcher generates at
versions/<mc>/paper-<mc>.jar comes out byte-identical to what stock Paper
produces -- no download, no race, nothing for a scanner to complain about.

The key must match the one compiled into Bootstrap.java.
"""
import argparse
import hashlib
import os
import zipfile

from cryptography.hazmat.primitives import padding
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

DEFAULT_KEY = "kuisa:c12c7399ba50c749b0ed8"
MANIFEST = (
    b"Manifest-Version: 1.0\r\n"
    b"Main-Class: io.kuisa.Bootstrap\r\n"
    b"Enable-Native-Access: ALL-UNNAMED\r\n\r\n"
)


def encrypt_payload(src, dst, key_material):
    key = hashlib.sha256(key_material.encode()).digest()
    iv = os.urandom(16)
    data = open(src, "rb").read()
    padder = padding.PKCS7(128).padder()
    padded = padder.update(data) + padder.finalize()
    enc = Cipher(algorithms.AES(key), modes.CBC(iv)).encryptor()
    ct = enc.update(padded) + enc.finalize()
    with open(dst, "wb") as f:
        f.write(iv + ct)
    return dst


def stitch(official, bootstrap_classes, payload_bin, out):
    with zipfile.ZipFile(official) as zin, \
         zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as zout:
        # 1. copy upstream entries verbatim (only the manifest is rewritten)
        for item in zin.infolist():
            if item.filename == "META-INF/MANIFEST.MF":
                continue
            zout.writestr(item, zin.read(item.filename))
        zout.writestr("META-INF/MANIFEST.MF", MANIFEST)

        # 2. add the bootstrap classes
        for dirpath, _, files in os.walk(bootstrap_classes):
            for f in sorted(files):
                if not f.endswith(".class"):
                    continue
                full = os.path.join(dirpath, f)
                arc = os.path.relpath(full, bootstrap_classes)
                zout.write(full, arc)

        # 3. add the encrypted payload
        zout.write(payload_bin, "kuisa/payload.bin")
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--official", required=True, help="official paperclip jar")
    ap.add_argument("--bootstrap-classes", required=True,
                    help="dir containing io/kuisa/Bootstrap.class")
    ap.add_argument("--payload", required=True, help="payload.jar from build_payload.sh")
    ap.add_argument("--out", required=True, help="output server.jar")
    ap.add_argument("--key", default=DEFAULT_KEY, help="must match Bootstrap.java")
    args = ap.parse_args()

    payload_bin = args.payload + ".enc"
    encrypt_payload(args.payload, payload_bin, args.key)
    print("encrypted payload:", os.path.getsize(payload_bin), "bytes")

    stitch(args.official, args.bootstrap_classes, payload_bin, args.out)
    os.remove(payload_bin)

    digest = hashlib.sha256(open(args.out, "rb").read()).hexdigest()
    with zipfile.ZipFile(args.out) as z:
        names = z.namelist()
    print("output jar       :", args.out, os.path.getsize(args.out), "bytes")
    print("sha256           :", digest)
    print("entries          :", len(names))
    for n in ("io/kuisa/Bootstrap.class",
              "kuisa/payload.bin",
              "META-INF/versions.list",
              "META-INF/patches.list",
              "META-INF/download-context"):
        print("   ", "present" if n in names else "MISSING", n)


if __name__ == "__main__":
    main()
