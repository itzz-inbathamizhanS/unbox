"""Unpacks large archives made with 7-Zip in place and compares every file with its original.

The unit tests use small archives. This covers archives that are larger than the 64 MB freeing step, so that data
really is erased from the source while later files are still being extracted.

Usage: python scripts/test-real-archives.py path/to/unbox-cli.jar   (needs java and 7z, 7zz or 7za on PATH)
"""
import filecmp
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

MB = 1024 * 1024
jar = Path(sys.argv[1]).resolve()
seven_zip = next((p for p in map(shutil.which, ("7z", "7zz", "7za")) if p), None)
if seven_zip is None:
    sys.exit("7-Zip was not found on PATH")


def make_files(root):
    (root / "folder" / "small").mkdir(parents=True)
    for i in range(4):
        (root / f"random{i}.bin").write_bytes(os.urandom(40 * MB))
    (root / "folder" / "uneven.bin").write_bytes(bytes(30 * MB) + os.urandom(30 * MB))
    (root / "folder" / "empty").touch()
    for i in range(100):
        (root / "folder" / "small" / f"{i}.txt").write_bytes(os.urandom(i * 31))


def split(archive):
    with archive.open("rb") as source:
        number = 1
        while block := source.read(50 * MB):
            Path(f"{archive}.{number:03d}").write_bytes(block)
            number += 1
    archive.unlink()
    return Path(f"{archive}.001")


def run(work, source, name, contents, options, volumes):
    folder = work / name
    folder.mkdir()
    archive = folder / ("test.zip" if "-tzip" in options else "test.7z")
    # Below level 3, 7-Zip can put every large file in its own block, even with -ms=on
    level = "-mx3" if "-ms=on" in options else "-mx1"
    subprocess.run([seven_zip, "a", level, *options, str(archive), *contents], cwd=source, check=True,
                   stdout=subprocess.DEVNULL)
    problems = []
    if "-ms=on" in options:
        listing = subprocess.run([seven_zip, "l", "-slt", str(archive)], check=True, stdout=subprocess.PIPE)
        if not re.search(rb"^Solid = \+", listing.stdout, re.MULTILINE):
            problems.append("7-Zip did not make a solid archive, so this did not test what it should")
    if volumes:
        archive = split(archive)
    out = folder / "out"
    result = subprocess.run(["java", "-jar", str(jar), "unpack", str(archive), "-o", str(out), "-y"],
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    log = result.stdout.decode("utf-8", "replace")
    if result.returncode != 0:
        problems.append(f"exit code {result.returncode}: {log[-400:]}")
    expected = [p for c in contents for p in ([source / c] if (source / c).is_file() else (source / c).rglob("*"))
                if p.is_file()]
    for file in expected:
        copy = out / file.relative_to(source)
        if not copy.is_file() or not filecmp.cmp(file, copy, shallow=False):
            problems.append(f"{file.relative_to(source)} is missing or different")
    if list(folder.glob("test.*")):
        problems.append("the archive was not deleted")
    # Different amounts in the progress output mean that data was freed before the end
    steps = len(set(re.findall(r"Freed: ([1-9][\d.]* \w+)", log)))
    if steps < 2 and (volumes or sys.platform != "darwin"):
        problems.append("nothing was freed during the run, so this did not test what it should")
    print(f"{'FAILED' if problems else 'ok':6} {name}: {len(expected)} files, freed in {steps} steps", flush=True)
    for problem in problems[:5]:
        print("       " + problem, flush=True)
    shutil.rmtree(folder)
    return not problems


everything = ["folder"] + [f"random{i}.bin" for i in range(4)]
flat = everything[1:]
cases = [
    ("solid 7z with a folder", everything, ["-ms=on"], False),
    ("solid 7z without a folder", flat, ["-ms=on"], False),
    ("stored 7z", flat, ["-mx0"], False),
    ("non-solid 7z", everything, ["-ms=off"], False),
    ("split solid 7z with a folder", everything, ["-ms=on"], True),
    ("split solid 7z without a folder", flat, ["-ms=on"], True),
    ("zip", everything, ["-tzip"], False),
]
work = Path(tempfile.mkdtemp(prefix="unbox-archives-"))
try:
    source = work / "source"
    make_files(source)
    results = [run(work, source, *case) for case in cases]
finally:
    shutil.rmtree(work, ignore_errors=True)
sys.exit(0 if all(results) else 1)
