"""Are the files that people download made of what we built on another computer, before the release?

    python3 .github/built.py FOLDER    compares each file in FOLDER with .github/built.txt, which goes with this commit

A package is compared by what is in it, each file by its SHA-256: two computers may pack the same files in another way. The
digests were made in the same images, but on another kind of processor, so a build image or a computer that puts something
into a file is seen before there is a release.
"""

import hashlib
import sys
import tarfile
import zipfile
from pathlib import Path


def digest(file: Path) -> str:
    if file.suffix in (".whl", ".jar"):
        with zipfile.ZipFile(file) as packed:
            inside = {name: packed.read(name) for name in packed.namelist()}
    elif file.suffix == ".tgz":
        with tarfile.open(file) as packed:
            inside = {entry.name: packed.extractfile(entry).read() for entry in packed if entry.isfile()}
    else:
        return hashlib.sha256(file.read_bytes()).hexdigest()
    rows = "".join(f"{hashlib.sha256(inside[name]).hexdigest()}  {name}\n" for name in sorted(inside))
    return hashlib.sha256(rows.encode()).hexdigest()


def main() -> int:
    files = sorted(file for file in Path(sys.argv[1]).rglob("*") if file.is_file())
    is_there = {file.name: digest(file) for file in files}
    lines = (Path(__file__).parent / "built.txt").read_text().splitlines()
    wanted = {name: number for number, name in (line.split("  ", 1) for line in lines) if name != "the export"}
    for name in sorted(wanted.keys() | is_there.keys()):
        same = wanted.get(name) == is_there.get(name)
        print(f"{'same     ' if same else 'DIFFERENT'} {name}: {is_there.get(name, 'not there')}")
    return wanted != is_there


if __name__ == "__main__":
    sys.exit(main())
