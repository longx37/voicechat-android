"""Run one native speech performance comparison; keep logs local, never pull audio."""
import argparse
import json
from pathlib import Path
import shutil
import subprocess
import sys


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True, help='Explicit adb device selector')
    parser.add_argument('--mode', choices=['graphs', 'memory', 'baseline', 'compare'], required=True)
    parser.add_argument('--stage', choices=['denoiser', 'decoder', 'all'], default='all')
    parser.add_argument('--candidates', help='Optional comma-separated native candidate labels')
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[1]
    bundled = root / 'tools/android-sdk/platform-tools/adb.exe'
    adb = str(bundled) if bundled.is_file() else shutil.which('adb')
    if adb is None:
        parser.error('Install Android platform-tools first')
    command = [adb, '-s', args.serial, 'shell', 'am', 'instrument', '-w']
    if args.mode in ['graphs', 'memory']:
        test = 'SpeechPerformanceProbeTest'
        if args.stage != 'all':
            command += ['-e', 'stages', args.stage]
        candidates = args.candidates or ('cpu4,cpu4_noarena,cpu4_nopack' if args.mode == 'memory' else None)
        if candidates:
            command += ['-e', 'candidates', candidates]
    else:
        test = 'SpeechPipelinePerformanceTest'
        command += ['-e', 'mode', args.mode]
    command += ['-e', 'class', f'local.voicechat.android.{test}',
                'local.voicechat.android.test/androidx.test.runner.AndroidJUnitRunner']
    folder = root / 'tools/local'
    folder.mkdir(parents=True, exist_ok=True)
    log = folder / f'performance-{args.mode}-{args.stage}.log'
    process = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                               text=True, encoding='utf-8', errors='replace')
    lines, records = [], []
    with log.open('w', encoding='utf-8') as output:
        for line in process.stdout:
            lines.append(line)
            output.write(line)
            output.flush()
            for prefix in ['performance_probe=', 'pipeline_performance=']:
                if prefix in line:
                    record = json.loads(line.split(prefix, 1)[1])
                    records.append(record)
                    print(json.dumps(record, ensure_ascii=True), flush=True)
            if any(value in line for value in ['OK (', 'FAILURES', 'Error in ']):
                print(line.strip(), flush=True)
    code = process.wait()
    passed = code == 0 and 'OK (1 test)' in ''.join(lines)
    log.with_suffix('.json').write_text(json.dumps({'passed': passed, 'records': records}, indent=2) + '\n', encoding='utf-8')
    if not passed:
        print('Comparison did not complete. See the local log:', log, file=sys.stderr)
    return 0 if passed else 1


if __name__ == '__main__':
    sys.exit(main())
