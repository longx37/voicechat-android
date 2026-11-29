"""Export a private desktop persona without chat history, credentials or weights."""
import argparse
import json
from pathlib import Path
import re
import sys
import zipfile

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--desktop-dir', type=Path, required=True)
parser.add_argument('--character', required=True)
parser.add_argument('--output', type=Path, default=Path(__file__).resolve().parents[1]/'dist/character-pack.zip')
args = parser.parse_args()
sys.path.insert(0, str(args.desktop_dir.resolve()))
import core
import persona
from player import player_profile
from proper_names import character_names

# Only this export process omits live clock text; Android adds its own clock.
persona.time_instructions = lambda _: ''
system, _ = persona.build_context(args.character, [], memory=None, timing={})
policy = persona.stage_policy(args.character)
folder = args.desktop_dir/'characters'/args.character
sources = {row['id']: row for row in persona.read_jsonl(folder/'sources.jsonl')}
scenes = []
allowed = policy.get('allowed_scene_ids')
for card in persona.read_jsonl(folder/'scene_cards.jsonl'):
    source = sources[card['id']]
    if allowed is not None and card['id'] not in allowed:
        continue
    summary = policy.get('scene_summaries', {}).get(card['id'], card['summary'])
    passages = source.get('passages', [])[:5]
    scenes.append({'id': card['id'], 'summary': summary, 'period': 'current' if allowed is not None else source['period'],
        'kind': source.get('kind', 'main'), 'evidence': passages,
        'tokens': persona.terms(summary+' '+' '.join(p['text'] for p in passages))})
readings = []
for person in character_names():
    aliases = {**person.get('aliases', {}), person['name']: person['kana'],
               person['name'].replace(' ', ''): person['kana'].replace(' ', '')}
    for name, reading in sorted(aliases.items(), key=lambda item: len(item[0]), reverse=True):
        pattern = re.escape(name).replace(r'\ ', r'[\s・·]*')
        if len(name) == 1:
            pattern += r'(?=さん|ちゃん|君|様|くん|さま|[、。！？!?「」『』]|[はもがをにと]|$)'
        readings.append({'pattern': pattern, 'reading': reading})
player = player_profile()
name, kana = player.get('name', '').split(), player.get('name_kana', '').split()
if len(name) == len(kana) == 2:
    readings.extend([{'pattern': re.escape(name[0])+r'[\s・·]*'+re.escape(name[1]), 'reading': ' '.join(kana)},
        {'pattern': re.escape(name[1]), 'reading': kana[1]},
        {'pattern': re.escape(name[0])+r'(?=さん|くん|君|ちゃん|様|さま)', 'reading': kana[0]}])
pack = {'schema': 1, 'kind': 'voicechat_character', 'id': args.character,
    'name': core.ROLES[args.character]['name'], 'stage_label': policy.get('label', '当前阶段'),
    'system_prompt': system, 'allowed_scene_ids': allowed, 'scenes': scenes, 'speech_readings': readings}
args.output.parent.mkdir(parents=True, exist_ok=True)
with zipfile.ZipFile(args.output, 'w', compression=zipfile.ZIP_DEFLATED) as archive:
    archive.writestr('character.json', json.dumps(pack, ensure_ascii=False, indent=2))
print('Exported private character pack. Chat history, memories and API credentials were excluded.')
