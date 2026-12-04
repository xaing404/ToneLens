#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把 classes.dex 写入已 link 的 APK（aapt2 产出的 zip），保持其余条目不变。"""
import sys
import zipfile


def main() -> None:
    base, dex, out = sys.argv[1], sys.argv[2], sys.argv[3]
    with zipfile.ZipFile(base, "r") as src:
        names = set(src.namelist())
        with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as dst:
            for item in src.infolist():
                if item.filename == "classes.dex":
                    continue
                dst.writestr(item, src.read(item.filename))
            if "classes.dex" not in names:
                dst.write(dex, "classes.dex")
    print("packaged", out)


if __name__ == "__main__":
    main()
