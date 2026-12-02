"""Check variable text/length graphs against independent PyTorch fixtures."""
import argparse
import hashlib
import json
from pathlib import Path
import sys
import time
import zipfile

APP = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(APP/'tools/python-deps'))
import numpy as np
import onnxruntime as ort


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--model-dir', type=Path, default=APP/'models/voice-local')
    parser.add_argument('--quick', action='store_true')
    parser.add_argument('--archive', type=Path, default=APP/'dist/voice-local.zip')
    args = parser.parse_args()
    directory = args.model_dir.resolve()
    manifest = json.loads((directory/'manifest.json').read_text(encoding='utf-8'))
    assert manifest['kind'] == 'free_text_tts'
    reference = {'reference_index': np.array([0], dtype=np.int64)} if manifest['schema'] == 3 else {}
    options = ort.SessionOptions()
    options.intra_op_num_threads = 4
    options.inter_op_num_threads = 1
    def session(name):
        return ort.InferenceSession(str(directory/name), options, providers=['CPUExecutionProvider'])
    frontend = session('frontend.onnx')
    names = [v.name for v in frontend.get_outputs()]
    cases = []
    checks = []
    for path in sorted(directory.glob('case-*.npz')):
        source = np.load(path)
        outputs = frontend.run(None, {'input_ids': source['input_ids'], **reference})
        errors = []
        for index, actual in enumerate(outputs):
            expected = source[f'output_{index}']
            np.testing.assert_allclose(actual, expected, atol=5e-4, rtol=5e-4)
            errors.append(float(np.max(np.abs(actual-expected))))
        cases.append((source, dict(zip(names[1:], outputs[1:]))))
        checks.append({'case': path.stem, 'tokens': int(source['input_ids'].shape[1]),
                       'frontend_max_abs': max(errors), 'predicted_frames': float(np.expm1(outputs[0][0]))})
        print('Frontend', checks[-1], flush=True)
    assert len(cases) >= 3
    if reference:
        source, _ = cases[0]
        for index, preset in enumerate(manifest['reference_presets']):
            frames = frontend.run(['log_frames'], {'input_ids': source['input_ids'],
                'reference_index': np.array([index], dtype=np.int64)})[0]
            assert np.isfinite(frames).all() and (np.expm1(frames) > 0).all(), preset
    del frontend
    denoiser = session('denoiser.onnx')
    for index, (source, kv) in enumerate(cases):
        errors = []
        for batch in (1, 3):
            inputs = {'x_t': np.tile(source['noise'], (batch, 1, 1)),
                      't': np.full(batch, .75, dtype=np.float32), **kv, **reference}
            actual = denoiser.run(None, inputs)[0]
            expected = source[f'velocity_{batch}']
            np.testing.assert_allclose(actual, expected, atol=5e-4, rtol=5e-4)
            errors.append(float(np.max(np.abs(actual-expected))))
        checks[index]['velocity_max_abs'] = max(errors)
        print('Denoiser', index, max(errors), flush=True)
    if reference:
        source, kv = cases[0]
        outputs = [denoiser.run(None, {'x_t': source['noise'], 't': np.array([.75], dtype=np.float32),
                    'reference_index': np.array([index], dtype=np.int64), **kv})[0]
                   for index, _ in enumerate(manifest['reference_presets'])]
        assert all(np.isfinite(value).all() for value in outputs)
        assert all(not np.allclose(value, previous, atol=1e-5, rtol=1e-5)
                   for index, value in enumerate(outputs) for previous in outputs[:index])
    rendered = []
    if not args.quick:
        times = (1-np.linspace(0, 1, 41, dtype=np.float32))*np.float32(.999)
        for index, (source, kv) in enumerate(cases):
            if 'reference_audio' not in source:
                continue
            x = source['noise'].copy()
            started = time.perf_counter()
            for step in range(40):
                t = times[step]
                batch = 3 if t >= .5 else 1
                velocity = denoiser.run(None, {'x_t': np.tile(x, (batch, 1, 1)),
                    't': np.full(batch, t, dtype=np.float32), **kv, **reference})[0]
                v = velocity[:1]
                if batch == 3:
                    v = v+3*(velocity[:1]-velocity[1:2])+5*(velocity[:1]-velocity[2:3])
                x += v*(times[step+1]-t)
            checks[index]['latent_mse'] = float(np.mean((x-source['reference_latent'])**2))
            checks[index]['diffusion_seconds'] = time.perf_counter()-started
            assert checks[index]['latent_mse'] < 1e-6
            rendered.append((index, x))
            print('Full diffusion', index, checks[index]['latent_mse'], flush=True)
    del denoiser
    decoder = session('decoder.onnx')
    import soundfile as sf
    for index, latent in rendered:
        actual = decoder.run(None, {'latent': latent})[0]
        expected = cases[index][0]['reference_audio']
        assert actual.shape == expected.shape
        assert np.isfinite(actual).all()
        error = float(np.mean((actual-expected)**2))
        assert error < 1e-3, error
        checks[index]['audio_mse'] = error
        checks[index]['audio_seconds'] = actual.shape[-1]/manifest['sample_rate']
        sf.write(directory/f'onnx-case-{index}.wav', actual.flatten(), manifest['sample_rate'])
        print('Full audio', index, error, checks[index]['audio_seconds'], flush=True)
    report = {'verified': not args.quick, 'checks': checks, 'phone_tested': False,
              'scope': manifest['scope']}
    (directory/'verification.json').write_text(json.dumps(report, indent=2), encoding='utf-8')
    if args.quick:
        print('Quick checks passed; no pack produced.', flush=True)
        return
    assert len(rendered) >= 2
    for name, spec in manifest['files'].items():
        path = directory/name
        assert path.stat().st_size == spec['bytes']
        with path.open('rb') as stream:
            digest = hashlib.sha256()
            while chunk := stream.read(1024*1024):
                digest.update(chunk)
            checksum = digest.hexdigest()
        assert checksum == spec['sha256'], name
    output = args.archive
    output.parent.mkdir(exist_ok=True)
    with zipfile.ZipFile(output, 'w', compression=zipfile.ZIP_STORED, allowZip64=True) as archive:
        for name in ('manifest.json', 'verification.json', *manifest['files']):
            archive.write(directory/name, name)
    print('Verified pack:', output, output.stat().st_size, flush=True)


if __name__ == '__main__':
    main()
