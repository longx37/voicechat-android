"""Upload a local model to a connected debug app, resuming a verified prefix.

This transfers PC files to Android. It never reads back audio or user reports.
The device test imports the archive from the app's private files directory.
"""
import argparse
import hashlib
from pathlib import Path
import re
import subprocess
import time


def main():
    app = Path(__file__).resolve().parents[1]
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--archive', type=Path, default=app/'dist/voice-local.zip')
    parser.add_argument('--adb', type=Path, default=app/'tools/android-sdk/platform-tools/adb.exe')
    parser.add_argument('--package', default='local.voicechat.android')
    args = parser.parse_args()
    assert re.fullmatch(r'[a-zA-Z0-9_.]+', args.package)
    archive = args.archive.resolve()
    size = archive.stat().st_size
    adb = str(args.adb.resolve())
    remote = 'files/incoming-voice.zip'
    def command(*parts):
        return subprocess.run([adb, 'shell', 'run-as', args.package, *parts],
                              capture_output=True, text=True, timeout=30)
    def remote_size():
        result = command('stat', '-c', '%s', remote)
        return int(result.stdout.strip()) if result.returncode == 0 else 0
    def checksum(limit):
        digest = hashlib.sha256()
        with archive.open('rb') as stream:
            while limit:
                chunk = stream.read(min(4*1024*1024, limit))
                assert chunk
                digest.update(chunk)
                limit -= len(chunk)
        return digest.hexdigest()
    offset = remote_size()
    if offset:
        assert offset <= size, 'Existing incoming archive is larger; inspect it before replacing.'
        actual = command('sha256sum', remote)
        assert actual.returncode == 0
        assert actual.stdout.split()[0] == checksum(offset), 'Existing prefix belongs to a different pack.'
        print('Verified existing prefix:', offset, 'bytes', flush=True)
    with archive.open('rb') as stream:
        stream.seek(offset)
        while offset < size:
            chunk = stream.read(64*1024*1024)
            # exec-in sets binary stdin on Windows; shell stdin would stop at Ctrl-Z.
            subprocess.run([adb, 'exec-in', f"run-as {args.package} sh -c 'cat >> {remote}'"],
                           input=chunk, check=True, timeout=60)
            offset += len(chunk)
            # Wireless adb can return before the remote cat finishes writing its last buffers.
            deadline = time.monotonic() + 5
            actual_size = remote_size()
            while actual_size < offset and time.monotonic() < deadline:
                time.sleep(.2)
                actual_size = remote_size()
            assert actual_size == offset, f'Interrupted at {actual_size} bytes. Run again to resume.'
            print(f'Uploaded {offset}/{size} bytes ({offset/size:.0%})', flush=True)
    actual = command('sha256sum', remote)
    assert actual.returncode == 0 and actual.stdout.split()[0] == checksum(size)
    print('Complete archive checksum verified on device.', flush=True)


if __name__ == '__main__':
    main()
