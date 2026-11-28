"""Check exported velocities against PyTorch, then create the importable pack."""
from pathlib import Path
import json
import sys
import time
import zipfile

APP=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(APP/'tools/python-deps'))
import numpy as np
import onnxruntime as ort


def main():
    folder=APP/'models/voice-benchmark'
    options=ort.SessionOptions()
    options.intra_op_num_threads=4
    options.inter_op_num_threads=1
    session=ort.InferenceSession(str(folder/'denoiser.onnx'),options,providers=['CPUExecutionProvider'])
    results=[]
    for batch in (1,3):
        case=np.load(folder/f'parity-{batch}.npz')
        started=time.perf_counter()
        actual=session.run(None,{'x_t':case['x_t'],'t':case['t']})[0]
        error=float(np.max(np.abs(actual-case['expected'])))
        np.testing.assert_allclose(actual,case['expected'],rtol=2e-3,atol=2e-3)
        results.append({'batch':batch,'max_absolute_error':error,'seconds':time.perf_counter()-started})
        print(results[-1],flush=True)
    rendered=None
    if '--quick' not in sys.argv:
        manifest=json.loads((folder/'manifest.json').read_text(encoding='utf-8'))
        shape=manifest['shape']
        x=np.fromfile(folder/'noise.bin',dtype='<f4').reshape(shape)
        started=time.perf_counter()
        times=(1-np.linspace(0,1,41,dtype=np.float32))*np.float32(0.999)
        for step in range(40):
            t=times[step]
            batch=3 if t>=0.5 else 1
            velocity=session.run(None,{'x_t':np.tile(x,(batch,1,1)),
                                       't':np.full(batch,t,dtype=np.float32)})[0]
            v=velocity[:1]
            if batch>1:
                v=v+3.0*(velocity[:1]-velocity[1:2])+5.0*(velocity[:1]-velocity[2:3])
            x=x+v*(times[step+1]-t)
            if step%10==0:print('CPU render',step+1,flush=True)
        rendered=x
        print('CPU diffusion seconds',time.perf_counter()-started,flush=True)
    del session
    decoder=ort.InferenceSession(str(folder/'decoder.onnx'),options,providers=['CPUExecutionProvider'])
    manifest=json.loads((folder/'manifest.json').read_text(encoding='utf-8'))
    zeros=np.zeros(manifest['shape'],dtype=np.float32)
    audio=decoder.run(None,{'latent':zeros})[0]
    import wave
    with wave.open(str(folder/'pc-reference.wav')) as reference:
        assert audio.shape[-1]==reference.getnframes(),(audio.shape,reference.getnframes())
    assert np.isfinite(audio).all()
    if rendered is None:
        print('Quick checks passed; no distributable pack was produced.',flush=True)
        return
    report={'velocity_parity':results,'decoder_shape':list(audio.shape),'verified':True,
            'scope':manifest['scope'],'phone_tested':False}
    if rendered is not None:
        import soundfile as sf
        actual=decoder.run(None,{'latent':rendered})[0].flatten()
        expected,rate=sf.read(folder/'pc-raw-reference.wav',dtype='float32')
        assert actual.shape==expected.shape
        report['complete_render_mse']=float(np.mean((actual-expected)**2))
        report['complete_render_max_abs_error']=float(np.max(np.abs(actual-expected)))
        report['audio_comparison']='Pre-watermark PyTorch decoder output; mobile benchmark does not implement SilentCipher.'
        assert report['complete_render_mse']<1e-3,report
        sf.write(folder/'onnx-cpu-reference.wav',actual,rate)
        print('Full rendered audio MSE',report['complete_render_mse'],flush=True)
    (folder/'verification.json').write_text(json.dumps(report,ensure_ascii=False,indent=2),encoding='utf-8')
    output=APP/'dist'
    output.mkdir(exist_ok=True)
    target=output/'voice-benchmark.zip'
    with zipfile.ZipFile(target,'w',compression=zipfile.ZIP_STORED,allowZip64=True) as archive:
        for name in ['manifest.json','verification.json',*manifest['files']]:
            archive.write(folder/name,name)
    print('Verified and packaged:',target,'bytes',target.stat().st_size,flush=True)


if __name__=='__main__':
    main()
