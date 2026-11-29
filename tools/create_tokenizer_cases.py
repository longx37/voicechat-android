"""Generate local parity cases from the upstream normalizer and HF tokenizer."""
import argparse
import json
from pathlib import Path
import random
import sys

APP = Path(__file__).resolve().parents[1]
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--model-dir', type=Path, default=APP/'models/voice-local')
parser.add_argument('--config', type=Path, default=APP/'tools/local/export-config.json')
args = parser.parse_args()
config = json.loads(args.config.read_text(encoding='utf-8'))
sys.path.insert(0, config['runtime_repo'])
from irodori_tts.text_normalization import normalize_text
from tokenizers import Tokenizer

tokenizer = Tokenizer.from_file(str(args.model_dir/'tokenizer.json'))
tokenizer.no_padding()
tokenizer.no_truncation()
meta = json.loads((args.model_dir/'tokenizer-meta.json').read_text(encoding='utf-8'))
forced = {int(k): v for k, v in meta['forced'].items()}
texts = ['こんにちは。今日はいい天気ですね。', 'おやすみなさい。また明日。',
         '少し休んで、お茶にしましょう。', '「（今日は　いい天気！！）」',
         '「こんにちは」「また明日」', '......こんにちは………', 'セブンイレブンで買いました。',
         '浦和レッズと楽天市場と東京都港区。', 'Hello world! 1 2 3', 'ＡＢＣ１２３！',
         '猫\n犬\t鳥[n]花\\[n\\]空', '🐱🫶𠀀é✓', 'a<s>b<unk>c<|assistant|>d',
         'alpha  beta   gamma', '▁こんにちは ▁ 世界', '　空白　', '（（猫））',
         '【「花」】', '「猫」？', '〜～—‐－①▼♀♂《》', '心筋梗塞と日常茶飯事。']
rng = random.Random(123)
alphabet = list('あいうえおかきくけこさしすせそたちつてとなにぬねの猫海空花鳥日月今明。、？！… ABCabc123\n\t') + ['🐱', 'é', '𠀀']
for _ in range(250):
    texts.append(''.join(rng.choice(alphabet) for _ in range(rng.randint(1, 90))))
cases = []
for text in texts:
    normalized = normalize_text(text).strip()
    if not normalized:
        continue
    ids = [meta['bos_id']]
    for token in tokenizer.encode(normalized, add_special_tokens=False).ids:
        ids.extend(forced.get(token, [token]))
    cases.append({'input': text, 'normalized': normalized, 'ids': ids})
output = args.model_dir/'tokenizer-parity.json'
output.write_text(json.dumps(cases, ensure_ascii=False, indent=2), encoding='utf-8')
print('Generated', len(cases), 'local tokenizer parity cases.')
