// Packs Model2Vec potion-base-8M (MIT, minishlab) for Tidy: the safetensors float32 embedding
// table becomes one int8 row per token with a float32 scale each (7.5 MB instead of 30 MB; the
// cosine similarities Tidy compares move by less than 1e-4), next to the WordPiece vocabulary.
//
//   node build-tidy-model.mjs <model.safetensors> <vocab.txt> <out dir>
//
// model.bin: "STV1", int32 rows, int32 dims (little-endian), rows float32 scales, rows*dims int8.
import { readFileSync, writeFileSync, mkdirSync, copyFileSync } from 'node:fs';
import { join } from 'node:path';

const [model, vocabFile, out] = process.argv.slice(2);
if (!model || !vocabFile || !out) { console.error('usage: build-tidy-model.mjs <model.safetensors> <vocab.txt> <out dir>'); process.exit(2); }

const buf = readFileSync(model);
const headerLen = Number(buf.readBigUInt64LE(0));
const header = JSON.parse(buf.subarray(8, 8 + headerLen).toString('utf8'));
const t = header.embeddings;
if (!t || t.dtype !== 'F32' || t.shape.length !== 2) throw new Error('unexpected tensor: ' + JSON.stringify(t));
const [rows, dims] = t.shape;
const start = 8 + headerLen + t.data_offsets[0];
const floats = new Float32Array(buf.buffer.slice(buf.byteOffset + start, buf.byteOffset + start + rows * dims * 4));

const vocab = readFileSync(vocabFile, 'utf8').split('\n');
if (vocab[vocab.length - 1] === '') vocab.pop();
if (vocab.length !== rows) throw new Error(`vocabulary has ${vocab.length} tokens, the table ${rows} rows`);

const head = Buffer.alloc(12);
head.write('STV1', 0, 'ascii');
head.writeInt32LE(rows, 4);
head.writeInt32LE(dims, 8);
const scales = Buffer.alloc(rows * 4);
const q = Buffer.alloc(rows * dims);
for (let r = 0; r < rows; r++) {
  let max = 0;
  for (let d = 0; d < dims; d++) max = Math.max(max, Math.abs(floats[r * dims + d]));
  const s = max > 0 ? max / 127 : 1;
  scales.writeFloatLE(s, r * 4);
  for (let d = 0; d < dims; d++) q.writeInt8(Math.max(-127, Math.min(127, Math.round(floats[r * dims + d] / s))), r * dims + d);
}
mkdirSync(out, { recursive: true });
writeFileSync(join(out, 'model.bin'), Buffer.concat([head, scales, q]));
copyFileSync(vocabFile, join(out, 'vocab.txt'));
console.log(`tidy model: ${rows} tokens x ${dims} dims -> ${join(out, 'model.bin')}`);
