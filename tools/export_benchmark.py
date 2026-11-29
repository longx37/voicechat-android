"""Export a fixed-sentence speech benchmark, NOT a general text-to-speech model.

Run with Irodori-TTS's Python. Original checkpoints and training environment
remain read-only. This fixture caches text/reference conditions on the PC;
Android measures actual diffusion and audio decoding, not a prerecorded WAV.
"""
from pathlib import Path
import hashlib
import json
import os
import sys

APP=Path(__file__).resolve().parents[1]

# Parse before loading the runtime so --help works without model dependencies.
import argparse
parser=argparse.ArgumentParser(description="Export a local fixed-sentence speech benchmark.")
parser.add_argument('--config',type=Path,default=APP/'tools/local/export-config.json')
parser.add_argument('--output-dir',type=Path,default=APP/'models/voice-benchmark')
parser.add_argument('--reference-only',action='store_true')
parser.add_argument('--free-text',action='store_true',help='Export a model pack accepting new text on the phone.')
args=parser.parse_args()
if not args.config.is_file():
    parser.error('Create a local config from tools/export-config.example.json; see README.md.')
config=json.loads(args.config.read_text(encoding='utf-8'))
required=('runtime_repo','base_checkpoint','adapter','codec','reference_audio')
missing=[key for key in required if not config.get(key)]
if missing:
    parser.error('Missing config fields: '+', '.join(missing))
sys.path.insert(0,str(APP/'tools/python-deps'))
sys.path.insert(0,str(Path(config['runtime_repo']).expanduser()))
if config.get('hf_home'):
    os.environ['HF_HOME']=str(Path(config['hf_home']).expanduser())
os.environ['HF_HUB_OFFLINE']='1'
os.environ['IRODORI_ATTENTION_BACKEND']='sdpa'
os.environ['IRODORI_SDPA_CUDNN']='0'
if os.name=='nt':
    dlls=[Path(value).expanduser() for value in config.get('dll_directories',[])]
    handles=[os.add_dll_directory(str(path)) for path in dlls if path.is_dir()]

import numpy as np
import torch
import irodori_tts.model as model_module
from irodori_tts.inference_runtime import InferenceRuntime,RuntimeKey,SamplingRequest,save_wav
from irodori_tts.lora import load_lora_adapter

OUT=args.output_dir.resolve()
BASE=Path(config['base_checkpoint']).expanduser()
ADAPTER=Path(config['adapter']).expanduser()
REFERENCE=Path(config['reference_audio']).expanduser()
CODEC=Path(config['codec']).expanduser()
TEXT=config.get('text','こんにちは。これは音声合成のテストです。')
SPOKEN=config.get('spoken_text',TEXT)


def digest(path):
    with Path(path).open('rb') as stream:
        h=hashlib.sha256()
        while chunk:=stream.read(1024*1024):h.update(chunk)
    return h.hexdigest()


def use_real_rotary(model):
    """Equivalent real-valued RoPE; ONNX has no ComplexFloat tensor type."""
    def frequencies(dim,end,theta=10000.0):
        frequency=1.0/(theta**(torch.arange(0,dim,2,dtype=torch.float32)/dim))
        angles=torch.outer(torch.arange(end,dtype=torch.float32),frequency)
        return torch.stack((torch.cos(angles),torch.sin(angles)),dim=-1)
    def rotate(x,freqs):
        pairs=x.float().reshape(*x.shape[:3],-1,2)
        real,imag=pairs[...,0],pairs[...,1]
        cos=freqs[None,:,None,:,0]
        sin=freqs[None,:,None,:,1]
        return torch.stack((real*cos-imag*sin,real*sin+imag*cos),dim=-1).reshape_as(x).type_as(x)
    model_module.precompute_freqs_cis=frequencies
    model_module.apply_rotary_emb=rotate
    for child in model.modules():
        if hasattr(child,'_freqs_cis_cache'):
            cache=child._freqs_cis_cache
            child._freqs_cis_cache=torch.empty(0,0,2,device=cache.device)


class FixedConditions(torch.nn.Module):
    def __init__(self,model,conditions):
        super().__init__()
        self.model=model
        self.fields=[]
        for name in ('text_state','text_mask','speaker_state','speaker_mask','caption_state','caption_mask'):
            value=conditions.get(name)
            if value is not None:
                self.register_buffer('fixed_'+name,value)
                self.fields.append(name)
        self.cache_names=[]
        for i,layer in enumerate(conditions['context_kv_cache']):
            names=[]
            for j,value in enumerate(layer):
                name=f'kv_{i}_{j}'
                self.register_buffer(name,value)
                names.append(name)
            self.cache_names.append(names)

    def forward(self,x_t,t):
        batch=x_t.shape[0]
        fields={name:getattr(self,'fixed_'+name)[:batch] for name in self.fields}
        cache=[tuple(getattr(self,name)[:batch] for name in names) for names in self.cache_names]
        return self.model.forward_with_encoded_conditions(x_t=x_t,t=t,context_kv_cache=cache,**fields)


class Decoder(torch.nn.Module):
    def __init__(self,codec,latent_dim,latent_steps):
        super().__init__()
        self.codec=codec.model
        self.latent_dim=latent_dim
        self.latent_steps=latent_steps

    def forward(self,latent):
        z=latent.reshape(1,-1,self.latent_dim)[:,:self.latent_steps]
        return self.codec.decode(z.transpose(1,2).contiguous())


def main():
    OUT.mkdir(parents=True,exist_ok=True)
    print('Loading the configured Small base and compatible adapter on GPU',flush=True)
    runtime=InferenceRuntime.from_key(RuntimeKey(checkpoint=str(BASE),
        codec_repo=str(CODEC),
        model_device='cuda',model_precision='fp32',codec_device='cpu'))
    runtime.model=load_lora_adapter(runtime.model,ADAPTER,is_trainable=False,torch_device='cuda').merge_and_unload()
    runtime.model.eval()
    if args.free_text:
        from free_text_export import export_free_text
        export_free_text(runtime, OUT, config, use_real_rotary, digest)
        return
    original=runtime.model.forward_with_encoded_conditions
    captured={}
    def capture(*args,**kwargs):
        batch=kwargs['x_t'].shape[0]
        if batch not in captured:
            captured[batch]={k:v for k,v in kwargs.items()}
        return original(*args,**kwargs)
    runtime.model.forward_with_encoded_conditions=capture
    decode_info={}
    original_decode=runtime.codec.decode_latent
    def capture_decode(latent):
        decode_info['latent_steps']=latent.shape[1]
        audio=original_decode(latent)
        save_wav(OUT/'pc-raw-reference.wav',audio.detach().cpu()[0],runtime.codec.sample_rate)
        return audio
    runtime.codec.decode_latent=capture_decode
    request=SamplingRequest(text=SPOKEN,ref_wav=str(REFERENCE),num_steps=40,seed=42,trim_tail=False)
    result=runtime.synthesize(request,log_fn=lambda line:print(line,flush=True))
    if args.reference_only:
        print('Saved pre-watermark reference for numerical comparison.',flush=True)
        return
    save_wav(OUT/'pc-reference.wav',result.audio,result.sample_rate)
    runtime.model.forward_with_encoded_conditions=original
    cfg_batch=max(captured)
    assert cfg_batch==3,'Expected conditional, text-unconditional, speaker-unconditional branches'
    example=captured[cfg_batch]
    noise=next(iter(captured.values()))['x_t'][:1].detach().float().cpu().numpy()
    noise.astype('<f4').tofile(OUT/'noise.bin')
    wrapper=FixedConditions(runtime.model,example).eval()
    with torch.inference_mode():
        for batch in (1,cfg_batch):
            x=example['x_t'][:batch].detach()
            t=torch.full((batch,),0.5,device=x.device,dtype=x.dtype)
            expected=wrapper(x,t).detach().cpu().numpy()
            np.savez(OUT/f'parity-{batch}.npz',x_t=x.cpu().numpy(),t=t.cpu().numpy(),expected=expected)
        use_real_rotary(runtime.model)
        for batch in (1,cfg_batch):
            case=np.load(OUT/f'parity-{batch}.npz')
            actual=wrapper(torch.from_numpy(case['x_t']).cuda(),torch.from_numpy(case['t']).cuda())
            np.testing.assert_allclose(actual.cpu().numpy(),case['expected'],rtol=2e-4,atol=2e-4)
        print('Exporting diffusion with fixed conditions and dynamic batch',flush=True)
        torch.onnx.export(wrapper,(example['x_t'],example['t']),str(OUT/'denoiser.onnx'),
            input_names=['x_t','t'],output_names=['velocity'],opset_version=18,dynamo=False,
            dynamic_axes={'x_t':{0:'batch'},'t':{0:'batch'},'velocity':{0:'batch'}},
            do_constant_folding=True)
    # Discard the text/DiT GPU runtime before tracing or checking the CPU codec.
    decoder=Decoder(runtime.codec,runtime.model_cfg.latent_dim,decode_info['latent_steps']).eval()
    latent=torch.zeros(noise.shape,dtype=torch.float32)
    print('Exporting audio decoder',flush=True)
    with torch.inference_mode():
        torch.onnx.export(decoder,(latent,),str(OUT/'decoder.onnx'),
                          input_names=['latent'],output_names=['audio'],opset_version=18,dynamo=False)
    manifest={'schema':1,'kind':'fixed_sentence_benchmark','voice_id':config.get('voice_id','example-voice'),'text':TEXT,'spoken_text':SPOKEN,
              'sample_rate':48000,'shape':list(noise.shape),'cfg_batch':cfg_batch,'cfg_scales':[3.0,5.0],
              'cfg_min_t':0.5,'default_steps':40,'adapter_sha256':digest(ADAPTER/'adapter_model.safetensors'),
              'schedule':'descending_0.999_to_0',
              'base_sha256':digest(BASE),'scope':'PC-prepared fixed text/reference conditions; phone runs diffusion + decoder. Not arbitrary text TTS.',
              'files':{}}
    for file in OUT.iterdir():
        if file.suffix in ('.onnx','.data','.bin','.wav'):
            manifest['files'][file.name]={'bytes':file.stat().st_size,'sha256':digest(file)}
    (OUT/'manifest.json').write_text(json.dumps(manifest,ensure_ascii=False,indent=2),encoding='utf-8')
    print('Export saved. Run verify_benchmark.py before packaging for the phone.',flush=True)


if __name__=='__main__':
    main()
