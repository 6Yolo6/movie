import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { randomUUID } from 'node:crypto';

const MAX_POSTER_BYTES = 15 * 1024 * 1024;
let sharpLoaderPromise = null;

async function loadSharp() {
  if (!sharpLoaderPromise) {
    sharpLoaderPromise = import('sharp').then(({ default: sharpModule }) => {
      sharpModule.cache(false);
      sharpModule.concurrency(1);
      return sharpModule;
    }).catch((err) => {
      sharpLoaderPromise = null;
      throw err;
    });
  }
  return sharpLoaderPromise;
}

function posterSourceUrl(posterUrl) {
  const value = String(posterUrl || '').trim();
  if (!value) return null;
  if (/^https?:\/\//i.test(value)) {
    return value
      .replace('://127.0.0.1:', '://host.docker.internal:')
      .replace('://localhost:', '://host.docker.internal:');
  }
  const configured = String(process.env.SOCIAL_POSTER_BASE_URL || process.env.MINIO_URL_PREFIX || '').trim();
  const base = /^https?:\/\//i.test(configured)
    ? configured
        .replace('://127.0.0.1:', '://host.docker.internal:')
        .replace('://localhost:', '://host.docker.internal:')
    : 'http://host.docker.internal:9000/gying/';
  return `${base.replace(/\/$/, '')}/${value.replace(/^\//, '').replace(/^media\//, '')}`;
}

async function readBoundedResponse(response, maxBytes) {
  const contentLengthHeader = response.headers.get('content-length');
  if (contentLengthHeader !== null) {
    const declaredLength = Number(contentLengthHeader);
    if (Number.isFinite(declaredLength) && (declaredLength <= 0 || declaredLength > maxBytes)) {
      await response.body?.cancel?.().catch(() => {});
      throw new Error(`Poster download returned invalid size: ${declaredLength}`);
    }
  }
  if (!response.body) {
    const bytes = Buffer.from(await response.arrayBuffer());
    if (!bytes.length || bytes.length > maxBytes) {
      throw new Error(`Poster download returned invalid size: ${bytes.length}`);
    }
    return bytes;
  }
  const reader = response.body.getReader();
  const chunks = [];
  let total = 0;
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      total += value.byteLength;
      if (total > maxBytes) {
        await reader.cancel().catch(() => {});
        throw new Error(`Poster download returned invalid size: ${total}`);
      }
      chunks.push(Buffer.from(value.buffer, value.byteOffset, value.byteLength));
    }
  } finally {
    reader.releaseLock();
  }
  if (!total) {
    throw new Error('Poster download returned invalid size: 0');
  }
  return Buffer.concat(chunks, total);
}

export async function preparePoster(posterUrl, fetchImpl = fetch) {
  const url = posterSourceUrl(posterUrl);
  if (!url) return null;
  const response = await fetchImpl(url, { redirect: 'error', signal: AbortSignal.timeout(30000) });
  if (!response.ok) throw new Error(`Poster download failed: HTTP ${response.status}`);
  const bytes = await readBoundedResponse(response, MAX_POSTER_BYTES);
  const sharp = await loadSharp();
  const jpeg = await sharp(bytes, { failOn: 'error', limitInputPixels: 32_000_000 })
    .rotate()
    .resize({ width: 1200, height: 1600, fit: 'inside', withoutEnlargement: true })
    .flatten({ background: '#ffffff' })
    .jpeg({ quality: 88, mozjpeg: true })
    .toBuffer();
  if (!jpeg.length || jpeg.length > MAX_POSTER_BYTES) throw new Error('Invalid prepared poster size');
  const file = path.join(os.tmpdir(), 'gying-social-' + randomUUID() + '.jpg');
  const handle = await fs.open(file, 'wx', 0o600);
  try {
    try { await handle.writeFile(jpeg); } finally { await handle.close(); }
    return file;
  } catch (error) {
    await fs.rm(file, { force: true }).catch(() => {});
    throw error;
  }
}
