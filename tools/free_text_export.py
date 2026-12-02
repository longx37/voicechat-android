"""Export the Small RF model with a local, changeable-text frontend.

Reference conditioning is prepared once from the owner's local recording.
New text, duration prediction, diffusion and decoding all run on the device.
"""
import json
import math
from pathlib import Path
import re

import numpy as np
import torch


class ExportBackbone(torch.nn.Module):
    """Supply explicit bidirectional masks instead of HF's Python mask factory."""
    def __init__(self, backbone):
        super().__init__()
        self.backbone = backbone
        self.window = backbone.config.sliding_window

    def forward(self, ids, mask):
        positions = torch.arange(ids.shape[1], device=ids.device)
        local = (positions[:, None] - positions[None, :]).abs() <= self.window
        valid = mask[:, None, None, :]
        zero = torch.zeros((), device=ids.device)
        low = torch.full((), torch.finfo(torch.float32).min, device=ids.device)
        masks = {
            'full_attention': torch.where(valid, zero, low),
            'sliding_attention': torch.where(valid & local[None, None], zero, low),
        }
        result = self.backbone(input_ids=ids, attention_mask=masks,
                               position_ids=positions[None], return_dict=True)
        return result.last_hidden_state * mask.unsqueeze(-1)


class TextFrontend(torch.nn.Module):
    def __init__(self, model, speaker, speaker_mask):
        super().__init__()
        self.model = model
        self.backbone = ExportBackbone(model.pretrained_text_backbone.backbone)
        self.register_buffer('speaker', speaker)
        self.register_buffer('speaker_mask', speaker_mask)

    def forward(self, input_ids, reference_index):
        mask = torch.ones_like(input_ids, dtype=torch.bool)
        text = self.model.text_norm(self.model.text_encoder(self.backbone, input_ids, mask))
        log_frames = self.model.predict_duration_log_frames(
            text_state=text, text_mask=mask, speaker_state=self.speaker.index_select(0, reference_index),
            speaker_mask=self.speaker_mask.index_select(0, reference_index), caption_state=None, caption_mask=None,
            duration_features=text.new_zeros((1, self.model.cfg.duration_aux_dim)),
            has_speaker=torch.ones(1, dtype=torch.bool, device=text.device),
            has_caption=torch.zeros(1, dtype=torch.bool, device=text.device))
        outputs = [log_frames]
        for block in self.model.blocks:
            attention = block.attention
            shape = (1, input_ids.shape[1], attention.heads, attention.head_dim)
            outputs.extend((attention.k_norm(attention.wk_text(text).reshape(shape)),
                            attention.wv_text(text).reshape(shape)))
        return tuple(outputs)


class VariableDenoiser(torch.nn.Module):
    def __init__(self, model, speaker, speaker_mask):
        super().__init__()
        self.model = model
        self.register_buffer('speaker', speaker)
        self.register_buffer('speaker_mask', speaker_mask)
        caption = speaker.new_zeros((1, 1, model.cfg.caption_dim_resolved))
        self.register_buffer('caption', caption)
        self.register_buffer('caption_mask', torch.zeros(1, 1, dtype=torch.bool, device=speaker.device))
        for i, block in enumerate(model.blocks):
            count = speaker.shape[0]
            context = block.attention.project_context_kv(
                speaker.new_zeros((count, 1, model.cfg.text_dim)), speaker, caption.expand(count, -1, -1))
            for j, value in enumerate(context[2:]):
                self.register_buffer(f'context_{i}_{j}', (value if j < 2 else value[:1]).detach())

    def forward(self, x_t, t, reference_index, *text_kv):
        batch = x_t.shape[0]
        branches = torch.arange(batch, device=x_t.device)
        text_mask = (branches != 1)[:, None].expand(batch, text_kv[0].shape[1])
        speaker_mask = self.speaker_mask.index_select(0, reference_index).expand(batch, -1) & (branches != 2)[:, None]
        cache = []
        for i in range(len(self.model.blocks)):
            pair = tuple(value.expand(batch, -1, -1, -1) for value in text_kv[2*i:2*i+2])
            fixed = [getattr(self, f'context_{i}_{j}').index_select(0, reference_index).expand(batch, -1, -1, -1)
                     for j in range(2)]
            fixed.extend(getattr(self, f'context_{i}_{j}').expand(batch, -1, -1, -1) for j in (2, 3))
            cache.append(pair + tuple(fixed))
        # Context states supply lengths; attention reads the cached projections.
        return self.model.forward_with_encoded_conditions(
            x_t=x_t, t=t, text_state=x_t.new_zeros((batch, text_kv[0].shape[1], self.model.cfg.text_dim)),
            text_mask=text_mask, speaker_state=self.speaker.index_select(0, reference_index).expand(batch, -1, -1),
            speaker_mask=speaker_mask, caption_state=self.caption.expand(batch, -1, -1),
            caption_mask=self.caption_mask.expand(batch, -1), context_kv_cache=cache)


class VariableDecoder(torch.nn.Module):
    def __init__(self, codec):
        super().__init__()
        self.codec = codec.model

    def forward(self, latent):
        return self.codec.decode(latent.transpose(1, 2).contiguous())


def export_free_text(runtime, out, config, real_rotary, digest):
    from irodori_tts.inference_runtime import SamplingRequest
    from irodori_tts.rf import sample_euler_rf_cfg
    from irodori_tts.text_normalization import normalize_text

    model = runtime.model
    cfg = model.cfg
    assert cfg.flow_parameterization == 'rf_velocity' and cfg.latent_patch_size == 1
    assert cfg.duration_architecture == 'token_sum_dual_adarn_zero_no_aux'
    assert cfg.use_caption_condition and cfg.use_speaker_condition_resolved
    out.mkdir(parents=True, exist_ok=True)
    # A marker prevents a partial re-export from looking like a distributable pack.
    (out/'manifest.json').unlink(missing_ok=True)
    reference_paths = {'natural': config['reference_audio']}
    extras = config.get('reference_presets', {})
    if 'natural' in extras or any(not re.fullmatch(r'[a-z][a-z0-9_-]{0,31}', key) for key in extras):
        raise ValueError('reference_presets requires short preset IDs; reference_audio supplies natural')
    reference_paths.update(extras)
    references = [runtime._load_reference_latent(
        req=SamplingRequest(text='こんにちは。', ref_wav=path), batch_size=1, messages=[]
    ) for path in reference_paths.values()]
    reference, reference_mask = references[0]
    ids, mask = runtime.tokenizer.batch_encode(['こんにちは。'])
    ids, mask = ids.to(runtime.model_device), mask.to(runtime.model_device)
    caption_ids = ids.new_ones((1, 1))
    caption_mask = torch.zeros_like(caption_ids, dtype=torch.bool)
    with torch.inference_mode():
        speakers = []
        masks = []
        for latent, latent_mask in references:
            encoded = model.encode_conditions(text_input_ids=ids, text_mask=mask,
                ref_latent=latent, ref_mask=latent_mask,
                caption_input_ids=caption_ids, caption_mask=caption_mask)
            speaker, speaker_mask = encoded[2:4]
            count = int(speaker_mask.sum().item())
            speakers.append(speaker[:, :count].detach())
            masks.append(speaker_mask[:, :count].detach())
        width = max(state.shape[1] for state in speakers)
        speaker = torch.cat([torch.nn.functional.pad(state, (0, 0, 0, width-state.shape[1])) for state in speakers])
        speaker_mask = torch.cat([torch.nn.functional.pad(state, (0, width-state.shape[1])) for state in masks])
        natural_index = ids.new_zeros(1)
        frontend = TextFrontend(model, speaker, speaker_mask).eval()
        cases = ['こんにちは。今日はいい天気ですね。', 'おやすみなさい。また明日。',
                 '窓を開けると、庭の花が静かに揺れていました。'*12]
        fixtures = []
        for index, text in enumerate(cases):
            normalized = normalize_text(text).strip()
            case_ids, case_mask = runtime.tokenizer.batch_encode([normalized])
            case_ids, case_mask = case_ids.cuda(), case_mask.cuda()
            assert case_ids.shape[1] <= runtime.default_text_max_len
            standard = model.text_norm(model.text_encoder(model.pretrained_text_backbone, case_ids, case_mask))
            exportable = model.text_norm(model.text_encoder(frontend.backbone, case_ids, case_mask))
            np.testing.assert_allclose(exportable.cpu(), standard.cpu(), atol=3e-4, rtol=3e-4)
            outputs = frontend(case_ids, natural_index)
            data = {'input_ids': case_ids.cpu().numpy()}
            data.update({f'output_{i}': value.cpu().numpy() for i, value in enumerate(outputs)})
            frames = max(13, min(375, round(math.expm1(outputs[0].item()))))
            noise = np.random.default_rng(42+index).standard_normal((1, frames, cfg.latent_dim)).astype(np.float32)
            data['noise'] = noise
            if index < 2:
                print(f'Preparing full PyTorch reference {index+1}', flush=True)
                latent = sample_euler_rf_cfg(model=model, text_input_ids=case_ids, text_mask=case_mask,
                    ref_latent=reference, ref_mask=reference_mask, caption_input_ids=caption_ids,
                    caption_mask=caption_mask, sequence_length=frames, initial_noise=torch.from_numpy(noise).cuda(),
                    seed=42, num_steps=40, cfg_scale_text=3.0, cfg_scale_speaker=5.0,
                    cfg_scale_caption=0.0, cfg_min_t=0.5, cfg_max_t=1.0, use_context_kv_cache=True)
                data['reference_latent'] = latent.cpu().numpy()
                data['reference_audio'] = runtime.codec.decode_latent(latent.cpu()).cpu().numpy()
            fixtures.append((case_ids, outputs, data))

        real_rotary(model)
        # Slice from an ample real-valued cache so exported length remains dynamic.
        import irodori_tts.model as model_module
        model._freqs_cis_cache = model_module.precompute_freqs_cis(model.head_dim, 4096).cuda()
        denoiser = VariableDenoiser(model, speaker, speaker_mask).eval()
        for index, (case_ids, outputs, data) in enumerate(fixtures):
            for batch in (1, 3):
                noise = torch.from_numpy(data['noise']).cuda().expand(batch, -1, -1)
                t = torch.full((batch,), 0.75, device=noise.device)
                data[f'velocity_{batch}'] = denoiser(noise, t, natural_index, *outputs[1:]).cpu().numpy()
            np.savez(out/f'case-{index}.npz', **data)

        first_ids, first_outputs, first_data = fixtures[0]
        output_names = ['log_frames'] + [f'text_kv_{i}' for i in range(2*cfg.num_layers)]
        print('Exporting variable-length text encoder, duration predictor and text KV', flush=True)
        torch.onnx.export(frontend, (first_ids, natural_index), str(out/'frontend.onnx'),
            input_names=['input_ids', 'reference_index'], output_names=output_names, opset_version=18,
            dynamo=False, do_constant_folding=True,
            dynamic_axes={'input_ids': {1: 'tokens'}, **{name: {1: 'tokens'} for name in output_names[1:]}})
        print('Exporting variable-length diffusion', flush=True)
        x = torch.from_numpy(first_data['noise']).cuda().expand(3, -1, -1)
        kv_names = output_names[1:]
        torch.onnx.export(denoiser, (x, torch.full((3,), .75, device=x.device), natural_index, *first_outputs[1:]),
            str(out/'denoiser.onnx'), input_names=['x_t', 't', 'reference_index', *kv_names], output_names=['velocity'],
            opset_version=18, dynamo=False, do_constant_folding=True,
            dynamic_axes={'x_t': {0: 'batch', 1: 'frames'}, 't': {0: 'batch'},
                          'velocity': {0: 'batch', 1: 'frames'}, **{name: {1: 'tokens'} for name in kv_names}})

    print('Exporting variable-length decoder', flush=True)
    decoder = VariableDecoder(runtime.codec).eval()
    with torch.inference_mode():
        torch.onnx.export(decoder, (torch.from_numpy(fixtures[0][2]['noise']),), str(out/'decoder.onnx'),
            input_names=['latent'], output_names=['audio'], opset_version=18, dynamo=False,
            dynamic_axes={'latent': {1: 'frames'}, 'audio': {2: 'samples'}})

    splitter = runtime.tokenizer.rare_token_splitter
    assert splitter is not None
    (out/'tokenizer.json').write_text(splitter.tokenizer.to_str(), encoding='utf-8')
    tokenizer_meta = {'bos_id': runtime.tokenizer.bos_token_id, 'pad_id': runtime.tokenizer.pad_token_id,
                      'forced': {str(k): v for k, v in splitter.forced.items()}}
    (out/'tokenizer-meta.json').write_text(json.dumps(tokenizer_meta), encoding='utf-8')
    manifest = {'schema': 3, 'kind': 'free_text_tts', 'reference_presets': list(reference_paths),
        'sample_rate': runtime.codec.sample_rate,
        'hop_length': int(runtime.codec.model.hop_length), 'latent_dim': cfg.latent_dim,
        'max_text_tokens': runtime.default_text_max_len, 'max_frames': 750, 'min_frames': 13,
        'cfg_batch': 3, 'cfg_scales': [3.0, 5.0], 'cfg_min_t': .5, 'default_steps': 40,
        'schedule': 'descending_0.999_to_0', 'text_kv_count': 2*cfg.num_layers,
        'base_sha256': digest(Path(config['base_checkpoint'])),
        'adapter_sha256': digest(Path(config['adapter'])/'adapter_model.safetensors'),
        'scope': 'On-device text encoding, duration prediction, diffusion and decoding with selectable local reference conditioning. No SilentCipher watermark.',
        'files': {}}
    for file in out.iterdir():
        if file.suffix in ('.onnx', '.data') or file.name.startswith('tokenizer'):
            manifest['files'][file.name] = {'bytes': file.stat().st_size, 'sha256': digest(file)}
    (out/'manifest.json').write_text(json.dumps(manifest, indent=2), encoding='utf-8')
    print('Export complete. Run tools/verify_voice.py before packaging.', flush=True)
