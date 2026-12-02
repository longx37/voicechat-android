"""Build and measure an optional INT8 candidate; keep the FP32 pack intact."""
import argparse
import gc
import hashlib
import json
import os
from pathlib import Path
import shutil
import sys
import time
import zipfile

APP = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(APP/'tools/python-deps'))
os.environ.setdefault('OMP_NUM_THREADS', '4')
import numpy as np
import onnxruntime as ort
from onnxruntime.quantization import QuantType, quantize_dynamic


def digest(path):
    checksum = hashlib.sha256()
    with path.open('rb') as stream:
        while chunk := stream.read(1024*1024):
            checksum.update(chunk)
    return checksum.hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source', type=Path, default=APP/'models/voice-local')
    parser.add_argument('--output', type=Path, default=APP/'models/voice-local-int8')
    parser.add_argument('--reuse-weights', action='store_true')
    args = parser.parse_args()
    source, output = args.source.resolve(), args.output.resolve()
    assert source != output
    manifest = json.loads((source/'manifest.json').read_text(encoding='utf-8'))
    assert manifest['kind'] == 'free_text_tts'
    reference_input = {'reference_index': np.array([0], dtype=np.int64)} if manifest['schema'] == 3 else {}
    output.mkdir(parents=True, exist_ok=True)
    (output/'manifest.json').unlink(missing_ok=True)
    for name in ('denoiser.onnx',):
        if args.reuse_weights and (output/name).is_file():
            continue
        print('Quantizing', name, flush=True)
        quantize_dynamic(str(source/name), str(output/name), per_channel=True,
            weight_type=QuantType.QInt8, op_types_to_quantize=['MatMul'],
            extra_options={'MatMulConstBOnly': True})
        gc.collect()
    for name in ('frontend.onnx', 'decoder.onnx', 'tokenizer.json', 'tokenizer-meta.json'):
        target = output/name
        if target.exists() and digest(target) != digest(source/name):
            target.unlink()
        if not target.exists():
            try: os.link(source/name, target)
            except OSError: shutil.copy2(source/name, target)
    options = ort.SessionOptions()
    options.intra_op_num_threads = 4
    options.inter_op_num_threads = 1
    def session(name):
        return ort.InferenceSession(str(output/name), options, providers=['CPUExecutionProvider'])
    frontend = session('frontend.onnx')
    names = [value.name for value in frontend.get_outputs()]
    cases = []
    checks = []
    for path in sorted(source.glob('case-*.npz')):
        fixture = np.load(path)
        actual = frontend.run(None, {'input_ids': fixture['input_ids'], **reference_input})
        expected_frames = float(np.expm1(fixture['output_0'][0]))
        frames = float(np.expm1(actual[0][0]))
        cosines = []
        for index, value in enumerate(actual[1:], 1):
            reference = fixture[f'output_{index}']
            similarity = float(np.sum(value*reference)/(np.linalg.norm(value)*np.linalg.norm(reference)))
            cosines.append(similarity)
        assert min(cosines) > .99
        assert abs(frames/expected_frames-1) < .05
        checks.append({'case': path.stem, 'duration_relative_error': abs(frames/expected_frames-1),
                       'min_kv_cosine': min(cosines), 'predicted_frames': frames})
        cases.append((fixture, dict(zip(names[1:], actual[1:]))))
        print('Frontend candidate', checks[-1], flush=True)
    del frontend
    gc.collect()
    denoiser = session('denoiser.onnx')
    rendered = []
    for index, (fixture, kv) in enumerate(cases):
        errors = []
        for batch in (1, 3):
            actual = denoiser.run(None, {'x_t': np.tile(fixture['noise'], (batch, 1, 1)),
                't': np.full(batch, .75, dtype=np.float32), **kv, **reference_input})[0]
            reference = fixture[f'velocity_{batch}']
            error = float(np.sqrt(np.mean((actual-reference)**2)/np.mean(reference**2)))
            assert error < .1
            errors.append(error)
        checks[index]['velocity_relative_rms'] = max(errors)
        print('Velocity candidate', index, max(errors), flush=True)
        if 'reference_audio' not in fixture:
            continue
        x = fixture['noise'].copy()
        times = (1-np.linspace(0, 1, 41, dtype=np.float32))*np.float32(.999)
        started = time.perf_counter()
        for step in range(40):
            t = times[step]
            batch = 3 if t >= .5 else 1
            velocity = denoiser.run(None, {'x_t': np.tile(x, (batch, 1, 1)),
                't': np.full(batch, t, dtype=np.float32), **kv, **reference_input})[0]
            v = velocity[:1]
            if batch == 3:
                v = v+3*(velocity[:1]-velocity[1:2])+5*(velocity[:1]-velocity[2:3])
            x += v*(times[step+1]-t)
        checks[index]['cpu_diffusion_seconds'] = time.perf_counter()-started
        rendered.append((index, x))
    del denoiser
    gc.collect()
    decoder = session('decoder.onnx')
    import soundfile as sf
    for index, latent in rendered:
        actual = decoder.run(None, {'latent': latent})[0]
        expected = cases[index][0]['reference_audio']
        assert actual.shape == expected.shape and np.isfinite(actual).all()
        checks[index]['audio_mse'] = float(np.mean((actual-expected)**2))
        sf.write(output/f'candidate-{index}.wav', actual.flatten(), manifest['sample_rate'])
        print('Audio candidate', index, checks[index]['audio_mse'], flush=True)
    manifest['precision'] = 'int8_dynamic'
    manifest['files'] = {name: {'bytes': (output/name).stat().st_size, 'sha256': digest(output/name)}
                          for name in manifest['files']}
    accepted = all(check.get('audio_mse', 0) < 1e-3 for check in checks)
    report = {'verified': accepted, 'precision': 'int8_dynamic', 'checks': checks,
              'listening_quality_verified': False, 'phone_tested': False,
              'note': 'Lossy candidate; select explicitly and compare listening quality. FP32 remains available.'}
    (output/'manifest.json').write_text(json.dumps(manifest, indent=2), encoding='utf-8')
    (output/'verification.json').write_text(json.dumps(report, indent=2), encoding='utf-8')
    target = APP/'dist/voice-local-int8.zip'
    if not accepted:
        target.unlink(missing_ok=True)
        print('Candidate exceeded FP32 audio comparison threshold; no installable pack produced.', flush=True)
        return
    with zipfile.ZipFile(target, 'w', compression=zipfile.ZIP_STORED, allowZip64=True) as archive:
        for name in ('manifest.json', 'verification.json', *manifest['files']):
            archive.write(output/name, name)
    print('Candidate pack bytes:', target.stat().st_size, flush=True)


if __name__ == '__main__':
    main()
