import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';

const pageSource = readFileSync(fileURLToPath(new URL('../src/app/movie/[id]/page.tsx', import.meta.url)), 'utf8');
const nextConfigSource = readFileSync(fileURLToPath(new URL('../next.config.ts', import.meta.url)), 'utf8');

test('movie detail SSR uses 60s ISR revalidation and bypasses cache on transient backend errors', () => {
  assert.match(pageSource, /export const revalidate = 60;/);
  assert.match(pageSource, /export async function generateStaticParams\(\)/);
  assert.match(pageSource, /next:\s*\{\s*revalidate:\s*60\s*\}/);
  assert.doesNotMatch(pageSource, /cache:\s*['"]no-store['"]/);
  assert.match(pageSource, /import\s*\{\s*connection\s*\}\s*from\s*['"]next\/server['"]/);
  assert.match(pageSource, /await connection\(\);/);
});

test('next.config.ts reserves bounded 8 MiB ISR memory cache', () => {
  assert.match(nextConfigSource, /cacheMaxMemorySize:\s*8\s*\*\s*1024\s*\*\s*1024/);
});
